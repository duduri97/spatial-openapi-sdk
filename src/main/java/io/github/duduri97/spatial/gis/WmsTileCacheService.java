package io.github.duduri97.spatial.gis;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Bounded LRU in-memory tile cache featuring:
 * 1) Layer-scoped revision epochs (preserving unrelated layer tiles on single-layer invalidations)
 * 2) Singleflight CompletableFuture request coalescing (preventing cache-miss stampedes)
 * 3) RFC 5861 stale-if-error fault isolation fallback
 */
@Service
public class WmsTileCacheService {

    private static final int MAX_CACHED_TILES = 128;
    static final long FRESH_TTL_MILLIS = 300_000L;
    static final long STALE_IF_ERROR_GRACE_MILLIS = 300_000L;

    public record CachedTile(byte[] pngBytes, String etag, long createdAtMs, String layerTag) {}

    public record TileResolution(CachedTile tile, String cacheHeader) {}

    public record CacheStats(
            long currentRevisionEpoch,
            int cachedTileCount,
            long hits,
            long misses,
            long coalescedHits,
            long notModified304,
            long staleIfErrorFallbacks,
            long invalidations,
            double hitRatioPercent,
            Instant lastInvalidatedAt
    ) {}

    private final Map<String, CachedTile> lruCache = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedTile> eldest) {
                    return size() > MAX_CACHED_TILES;
                }
            }
    );

    private final ConcurrentHashMap<String, CompletableFuture<TileResolution>> inFlightRenders =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> layerEpochs = new ConcurrentHashMap<>();

    private final LongSupplier clockMs;
    private final AtomicLong compositeRevisionEpoch = new AtomicLong(1L);
    private final AtomicLong globalResetEpoch = new AtomicLong(0L);
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong coalescedHits = new AtomicLong();
    private final AtomicLong notModified304 = new AtomicLong();
    private final AtomicLong staleIfErrorFallbacks = new AtomicLong();
    private final AtomicLong invalidations = new AtomicLong();
    private volatile Instant lastInvalidatedAt = Instant.now();

    @Autowired
    public WmsTileCacheService() {
        this(System::currentTimeMillis);
    }

    WmsTileCacheService(LongSupplier clockMs) {
        this.clockMs = clockMs;
    }

    public long currentEpoch() {
        return compositeRevisionEpoch.get();
    }

    public long currentEpochForLayer(String layerFilter) {
        if (layerFilter == null || layerFilter.isBlank() || "ALL".equalsIgnoreCase(layerFilter)) {
            return compositeRevisionEpoch.get();
        }
        String norm = normalizeLayerTag(layerFilter);
        AtomicLong scoped = layerEpochs.get(norm);
        return globalResetEpoch.get() + (scoped == null ? 1L : scoped.get());
    }

    public String buildCacheKey(long epoch, int width, int height, String crs, double[] wgs84Bbox, String layerFilter, boolean transparent) {
        String tag = normalizeLayerTag(layerFilter);
        return String.format(Locale.ROOT, "r%d|%dx%d|%s|%.5f,%.5f,%.5f,%.5f|%s|%b",
                epoch,
                width,
                height,
                crs,
                wgs84Bbox[0],
                wgs84Bbox[1],
                wgs84Bbox[2],
                wgs84Bbox[3],
                tag,
                transparent);
    }

    public String computeEtag(long epoch, String cacheKey) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(cacheKey.getBytes(StandardCharsets.UTF_8));
            String shortHex = HexFormat.of().formatHex(digest, 0, 8);
            return "\"wms-r" + epoch + "-" + shortHex + "\"";
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public CachedTile getIfFresh(String cacheKey) {
        CachedTile entry = lruCache.get(cacheKey);
        if (entry == null) {
            return null;
        }
        long ageMs = clockMs.getAsLong() - entry.createdAtMs();
        if (ageMs <= FRESH_TTL_MILLIS) {
            return entry;
        }
        if (ageMs > FRESH_TTL_MILLIS + STALE_IF_ERROR_GRACE_MILLIS) {
            lruCache.remove(cacheKey, entry);
        }
        return null;
    }

    public CachedTile getStaleIfError(String cacheKey) {
        CachedTile entry = lruCache.get(cacheKey);
        if (entry == null) {
            return null;
        }
        long ageMs = clockMs.getAsLong() - entry.createdAtMs();
        if (ageMs > FRESH_TTL_MILLIS + STALE_IF_ERROR_GRACE_MILLIS) {
            lruCache.remove(cacheKey, entry);
            return null;
        }
        staleIfErrorFallbacks.incrementAndGet();
        return entry;
    }

    /**
     * Singleflight stampede-coalescing loader: when N concurrent callers miss on the same cacheKey,
     * exactly 1 leader executes renderSupplier while the remaining N-1 callers share the in-flight Future.
     */
    public TileResolution getOrRenderSingleflight(
            long epoch,
            String layerFilter,
            String cacheKey,
            String etag,
            Callable<byte[]> renderSupplier) throws IOException {
        CachedTile fresh = getIfFresh(cacheKey);
        if (fresh != null) {
            recordHit();
            return new TileResolution(fresh, "HIT");
        }

        CompletableFuture<TileResolution> ownFuture = new CompletableFuture<>();
        CompletableFuture<TileResolution> existing = inFlightRenders.putIfAbsent(cacheKey, ownFuture);
        if (existing != null) {
            // Follower path: coalesce onto leader's in-flight render without hitting DB or allocating BufferedImage
            try {
                TileResolution leaderRes = existing.get(5, TimeUnit.SECONDS);
                if ("STALE_IF_ERROR".equals(leaderRes.cacheHeader())) {
                    return leaderRes;
                }
                hits.incrementAndGet();
                coalescedHits.incrementAndGet();
                return new TileResolution(leaderRes.tile(), "COALESCED_HIT");
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted awaiting singleflight tile render", ie);
            } catch (ExecutionException | TimeoutException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                if (cause instanceof IOException ioe) {
                    throw ioe;
                }
                throw new IOException("Singleflight leader render failed", ee);
            }
        }

        // Leader path
        try {
            byte[] pngBytes = renderSupplier.call();
            CachedTile stored = putTile(epoch, layerFilter, cacheKey, etag, pngBytes);
            TileResolution res = new TileResolution(stored, "MISS");
            ownFuture.complete(res);
            return res;
        } catch (Exception ex) {
            CachedTile stale = getStaleIfError(cacheKey);
            if (stale != null) {
                TileResolution fallback = new TileResolution(stale, "STALE_IF_ERROR");
                ownFuture.complete(fallback);
                return fallback;
            }
            ownFuture.completeExceptionally(ex);
            if (ex instanceof RuntimeException re) {
                throw re;
            }
            if (ex instanceof IOException ioe) {
                throw ioe;
            }
            throw new IOException("Tile render failed", ex);
        } catch (Throwable t) {
            ownFuture.completeExceptionally(t);
            throw t;
        } finally {
            inFlightRenders.remove(cacheKey, ownFuture);
        }
    }

    public void recordHit() {
        hits.incrementAndGet();
    }

    public void recordNotModified() {
        hits.incrementAndGet();
        notModified304.incrementAndGet();
    }

    public CachedTile putTile(long epoch, String layerFilter, String cacheKey, String etag, byte[] pngBytes) {
        misses.incrementAndGet();
        String tag = normalizeLayerTag(layerFilter);
        CachedTile cached = new CachedTile(pngBytes, etag, clockMs.getAsLong(), tag);
        if (epoch == currentEpochForLayer(layerFilter)) {
            lruCache.put(cacheKey, cached);
        }
        return cached;
    }

    /**
     * Scoped layer invalidation: bumps the target layer's epoch + composite ALL epoch,
     * preserving cached tiles belonging to unrelated single layers.
     */
    public long invalidateLayer(String layer) {
        String targetTag = normalizeLayerTag(layer);
        layerEpochs.computeIfAbsent(targetTag, k -> new AtomicLong(1L)).incrementAndGet();
        long nextComposite = compositeRevisionEpoch.incrementAndGet();
        synchronized (lruCache) {
            lruCache.entrySet().removeIf(e -> {
                String entryTag = e.getValue().layerTag();
                return "ALL".equals(entryTag) || targetTag.equals(entryTag);
            });
        }
        invalidations.incrementAndGet();
        lastInvalidatedAt = Instant.now();
        return nextComposite;
    }

    public long invalidateAll() {
        long nextEpoch = compositeRevisionEpoch.incrementAndGet();
        globalResetEpoch.incrementAndGet();
        lruCache.clear();
        invalidations.incrementAndGet();
        lastInvalidatedAt = Instant.now();
        return nextEpoch;
    }

    private static String normalizeLayerTag(String layerFilter) {
        if (layerFilter == null || layerFilter.isBlank()) {
            return "ALL";
        }
        return layerFilter.trim().toUpperCase(Locale.ROOT);
    }

    public CacheStats getStats() {
        long h = hits.get();
        long m = misses.get();
        long total = h + m;
        double ratio = total == 0 ? 0.0 : Math.round((h * 1000.0) / total) / 10.0;
        return new CacheStats(
                compositeRevisionEpoch.get(),
                lruCache.size(),
                h,
                m,
                coalescedHits.get(),
                notModified304.get(),
                staleIfErrorFallbacks.get(),
                invalidations.get(),
                ratio,
                lastInvalidatedAt
        );
    }
}
