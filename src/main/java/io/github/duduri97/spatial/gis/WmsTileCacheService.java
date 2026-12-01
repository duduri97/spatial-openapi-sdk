package io.github.duduri97.spatial.gis;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Bounded LRU in-memory tile cache with revision-aware ETag generation, downstream invalidation,
 * and RFC 5861 stale-if-error fault isolation fallback.
 */
@Service
public class WmsTileCacheService {

    private static final int MAX_CACHED_TILES = 128;
    static final long FRESH_TTL_MILLIS = 300_000L;
    static final long STALE_IF_ERROR_GRACE_MILLIS = 300_000L;

    public record CachedTile(byte[] pngBytes, String etag, long createdAtMs) {}

    public record CacheStats(
            long currentRevisionEpoch,
            int cachedTileCount,
            long hits,
            long misses,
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

    private final LongSupplier clockMs;
    private final AtomicLong revisionEpoch = new AtomicLong(1L);
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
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
        return revisionEpoch.get();
    }

    public String buildCacheKey(long epoch, int width, int height, String crs, double[] wgs84Bbox, String layerFilter, boolean transparent) {
        return String.format(Locale.ROOT, "r%d|%dx%d|%s|%.5f,%.5f,%.5f,%.5f|%s|%b",
                epoch,
                width,
                height,
                crs,
                wgs84Bbox[0],
                wgs84Bbox[1],
                wgs84Bbox[2],
                wgs84Bbox[3],
                layerFilter == null ? "ALL" : layerFilter,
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

    public void recordHit() {
        hits.incrementAndGet();
    }

    public void recordNotModified() {
        hits.incrementAndGet();
        notModified304.incrementAndGet();
    }

    public CachedTile putTile(long epoch, String cacheKey, String etag, byte[] pngBytes) {
        misses.incrementAndGet();
        CachedTile cached = new CachedTile(pngBytes, etag, clockMs.getAsLong());
        if (epoch == revisionEpoch.get()) {
            lruCache.put(cacheKey, cached);
        }
        return cached;
    }

    public long invalidateAll() {
        long nextEpoch = revisionEpoch.incrementAndGet();
        lruCache.clear();
        invalidations.incrementAndGet();
        lastInvalidatedAt = Instant.now();
        return nextEpoch;
    }

    public CacheStats getStats() {
        long h = hits.get();
        long m = misses.get();
        long total = h + m;
        double ratio = total == 0 ? 0.0 : Math.round((h * 1000.0) / total) / 10.0;
        return new CacheStats(
                revisionEpoch.get(),
                lruCache.size(),
                h,
                m,
                notModified304.get(),
                staleIfErrorFallbacks.get(),
                invalidations.get(),
                ratio,
                lastInvalidatedAt
        );
    }
}
