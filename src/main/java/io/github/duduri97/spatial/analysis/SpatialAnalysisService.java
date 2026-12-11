package io.github.duduri97.spatial.analysis;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Clean-room Common Spatial Analysis Engine with:
 * - 6 geospatial operations (BUFFER, AREA_LENGTH, DISTANCE, BBOX_CLIP, INTERSECT_CHECK, CENTROID)
 * - Concurrency gate (max 2 active, max 20 queued) + P -> S/F execution ledger
 * - 1-hour snapshot cache with 30-second failure backoff for catalog summaries
 */
@Service
public class SpatialAnalysisService {

    private static final double EARTH_RADIUS_M = 6_371_008.8;
    private static final int MAX_CONCURRENT = 2;
    private static final int MAX_WAITING_QUEUE = 20;
    private static final long CACHE_TTL_MS = 3_600_000L;
    private static final long FAILURE_BACKOFF_MS = 30_000L;

    private final Semaphore execGate = new Semaphore(MAX_CONCURRENT, true);
    private final AtomicInteger waitingCount = new AtomicInteger(0);
    private final Map<String, AnalysisJobRecord> ledger = new ConcurrentHashMap<>();

    private record CatalogSnapshot(Map<String, Object> payload, long expiresAtMs) {
    }

    private final AtomicReference<CatalogSnapshot> catalogCache = new AtomicReference<>();
    private volatile long nextRetryAfterFailureMs = 0L;

    public record AnalysisRequest(
            String type,
            double lon1,
            double lat1,
            Double lon2,
            Double lat2,
            Double radiusMeters
    ) {
    }

    public record AnalysisJobRecord(
            String jobId,
            String ownerId,
            String type,
            String status,
            Map<String, Object> result,
            Instant createdAt,
            Instant completedAt
    ) {
    }

    public AnalysisJobRecord execute(String ownerId, AnalysisRequest req) {
        if (req == null || req.type() == null || req.type().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Analysis type is required");
        }
        if (waitingCount.incrementAndGet() > MAX_WAITING_QUEUE) {
            waitingCount.decrementAndGet();
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Spatial analysis queue full (max 20)");
        }

        String jobId = "anls-" + UUID.randomUUID().toString().substring(0, 8);
        String op = req.type().trim().toUpperCase(Locale.ROOT);
        Instant start = Instant.now();
        ledger.put(jobId, new AnalysisJobRecord(jobId, ownerId, op, "PENDING", Map.of(), start, null));

        boolean acquired = false;
        try {
            execGate.acquire();
            acquired = true;
            Map<String, Object> out = computeOperation(op, req);
            AnalysisJobRecord done = new AnalysisJobRecord(jobId, ownerId, op, "SUCCEEDED", out, start, Instant.now());
            ledger.put(jobId, done);
            return done;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            AnalysisJobRecord failed = new AnalysisJobRecord(jobId, ownerId, op, "FAILED", Map.of("error", "Interrupted"), start, Instant.now());
            ledger.put(jobId, failed);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Analysis interrupted");
        } catch (ResponseStatusException ex) {
            ledger.put(jobId, new AnalysisJobRecord(jobId, ownerId, op, "FAILED", Map.of("error", ex.getReason()), start, Instant.now()));
            throw ex;
        } finally {
            if (acquired) {
                execGate.release();
            }
            waitingCount.decrementAndGet();
        }
    }

    public List<AnalysisJobRecord> historyForOwner(String ownerId) {
        return ledger.values().stream()
                .filter(r -> r.ownerId().equals(ownerId))
                .sorted((a, b) -> b.createdAt().compareTo(a.createdAt()))
                .limit(20)
                .toList();
    }

    public Map<String, Object> getCachedCatalogWithBackoff(boolean simulateUpstreamFailure) {
        long now = Instant.now().toEpochMilli();
        CatalogSnapshot cached = catalogCache.get();
        if (cached != null && cached.expiresAtMs() > now) {
            return cached.payload();
        }
        if (now < nextRetryAfterFailureMs) {
            return Map.of("status", "DEGRADED_BACKOFF", "operations", List.of(), "retryAfterMs", nextRetryAfterFailureMs - now);
        }
        if (simulateUpstreamFailure) {
            nextRetryAfterFailureMs = now + FAILURE_BACKOFF_MS;
            return Map.of("status", "FAIL_CLOSED_EMPTY", "operations", List.of(), "backoffMs", FAILURE_BACKOFF_MS);
        }
        Map<String, Object> fresh = Map.of(
                "status", "OK",
                "operations", List.of("BUFFER", "AREA_LENGTH", "DISTANCE", "BBOX_CLIP", "INTERSECT_CHECK", "CENTROID"),
                "maxConcurrent", MAX_CONCURRENT,
                "maxQueue", MAX_WAITING_QUEUE,
                "cachedAt", Instant.now().toString()
        );
        catalogCache.set(new CatalogSnapshot(fresh, now + CACHE_TTL_MS));
        return fresh;
    }

    private Map<String, Object> computeOperation(String op, AnalysisRequest req) {
        Map<String, Object> res = new LinkedHashMap<>();
        double lon2 = req.lon2() != null ? req.lon2() : req.lon1() + 0.004;
        double lat2 = req.lat2() != null ? req.lat2() : req.lat1() + 0.003;
        double radius = req.radiusMeters() != null ? Math.max(10.0, Math.min(50_000.0, req.radiusMeters())) : 250.0;

        switch (op) {
            case "BUFFER" -> {
                List<List<Double>> ring = buildCirclePolygon(req.lon1(), req.lat1(), radius, 16);
                res.put("radiusMeters", radius);
                res.put("areaSqm", Math.round(Math.PI * radius * radius * 10.0) / 10.0);
                res.put("perimeterMeters", Math.round(2 * Math.PI * radius * 10.0) / 10.0);
                res.put("vertexCount", ring.size());
                res.put("geojson", Map.of("type", "Polygon", "coordinates", List.of(ring)));
            }
            case "DISTANCE" -> {
                double dist = haversineMeters(req.lon1(), req.lat1(), lon2, lat2);
                res.put("distanceMeters", Math.round(dist * 100.0) / 100.0);
                res.put("distanceKm", Math.round((dist / 1000.0) * 1000.0) / 1000.0);
            }
            case "AREA_LENGTH" -> {
                double dx = haversineMeters(req.lon1(), req.lat1(), lon2, req.lat1());
                double dy = haversineMeters(req.lon1(), req.lat1(), req.lon1(), lat2);
                res.put("widthMeters", Math.round(dx * 100.0) / 100.0);
                res.put("heightMeters", Math.round(dy * 100.0) / 100.0);
                res.put("areaSqm", Math.round(dx * dy * 10.0) / 10.0);
                res.put("perimeterMeters", Math.round(2 * (dx + dy) * 100.0) / 100.0);
            }
            case "INTERSECT_CHECK" -> {
                double dist = haversineMeters(req.lon1(), req.lat1(), lon2, lat2);
                boolean intersects = dist <= radius * 2.0;
                res.put("centerDistanceMeters", Math.round(dist * 100.0) / 100.0);
                res.put("combinedRadiusMeters", radius * 2.0);
                res.put("intersects", intersects);
            }
            case "BBOX_CLIP" -> {
                double minLon = Math.min(req.lon1(), lon2);
                double maxLon = Math.max(req.lon1(), lon2);
                double minLat = Math.min(req.lat1(), lat2);
                double maxLat = Math.max(req.lat1(), lat2);
                res.put("bbox", List.of(minLon, minLat, maxLon, maxLat));
                res.put("clippedAreaSqm", Math.round(haversineMeters(minLon, minLat, maxLon, minLat)
                        * haversineMeters(minLon, minLat, minLon, maxLat) * 10.0) / 10.0);
            }
            case "CENTROID" -> {
                res.put("centroidLon", Math.round(((req.lon1() + lon2) / 2.0) * 1_000_000.0) / 1_000_000.0);
                res.put("centroidLat", Math.round(((req.lat1() + lat2) / 2.0) * 1_000_000.0) / 1_000_000.0);
            }
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported analysis type: " + op);
        }
        return res;
    }

    private static List<List<Double>> buildCirclePolygon(double lon, double lat, double radiusM, int segments) {
        List<List<Double>> ring = new ArrayList<>(segments + 1);
        double latRad = Math.toRadians(lat);
        double dLat = radiusM / 111_320.0;
        double dLon = radiusM / (111_320.0 * Math.max(0.1, Math.cos(latRad)));
        for (int i = 0; i <= segments; i++) {
            double ang = (2.0 * Math.PI * i) / segments;
            ring.add(List.of(
                    Math.round((lon + dLon * Math.cos(ang)) * 1_000_000.0) / 1_000_000.0,
                    Math.round((lat + dLat * Math.sin(ang)) * 1_000_000.0) / 1_000_000.0
            ));
        }
        return ring;
    }

    private static double haversineMeters(double lon1, double lat1, double lon2, double lat2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * EARTH_RADIUS_M * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }
}
