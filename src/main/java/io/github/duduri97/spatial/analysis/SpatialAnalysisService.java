package io.github.duduri97.spatial.analysis;

import io.github.duduri97.spatial.analysis.ShapeCalculator.Measured;
import io.github.duduri97.spatial.common.BusyException;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The first analysis API, for one or two positions instead of shapes: circles and boxes around them.
 * Real shapes go to {@link ShapeAnalysisController}. The history here is a demonstration: it lives in memory and
 * believes the name in X-Actor-Id.
 */
@Service
public class SpatialAnalysisService {

    private static final GeometryFactory SHAPES = new GeometryFactory();
    private static final double EARTH_RADIUS_M = 6_371_008.8;
    private static final List<String> OPERATIONS = List.of("BUFFER", "AREA_LENGTH", "DISTANCE", "BBOX_CLIP", "INTERSECT_CHECK", "CENTROID");
    private static final int MAX_OWNER_LENGTH = 100;
    private static final double DEFAULT_RADIUS_M = 250.0;
    private static final int MAX_HISTORY = 1_000;
    private static final int MAX_HISTORY_PER_OWNER = 20;
    private static final long CACHE_TTL_MS = 3_600_000L;
    private static final long FAILURE_BACKOFF_MS = 30_000L;

    private final AnalysisGate gate;
    private final ShapeCalculator calculator;
    /** Newest last. */
    private final Deque<AnalysisJobRecord> history = new ArrayDeque<>();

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
            Double radiusMeters,
            @JsonDeserialize(using = Present.class) Boolean geometry
    ) {
    }

    /** Notices a value without keeping it: this address does not limit how much is sent. */
    static class Present extends ValueDeserializer<Boolean> {
        @Override
        public Boolean deserialize(JsonParser parser, DeserializationContext context) {
            parser.skipChildren();
            return true;
        }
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

    public SpatialAnalysisService(AnalysisGate gate, ShapeCalculator calculator) {
        this.gate = gate;
        this.calculator = calculator;
    }

    public AnalysisJobRecord execute(String ownerId, AnalysisRequest req) {
        if (req == null || req.type() == null || req.type().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Analysis type is required");
        }
        String op = req.type().trim().toUpperCase(Locale.ROOT);
        if (!OPERATIONS.contains(op)) {
            throw new IllegalArgumentException("Unsupported analysis type");
        }
        if (ownerId.length() > MAX_OWNER_LENGTH) {
            throw new IllegalArgumentException("X-Actor-Id is too long");
        }
        String jobId = "anls-" + UUID.randomUUID().toString().substring(0, 8);
        Instant start = Instant.now();
        try {
            Map<String, Object> out = gate.run(() -> computeOperation(op, req));
            return remember(new AnalysisJobRecord(jobId, ownerId, op, "SUCCEEDED", out, start, Instant.now()));
        } catch (BusyException | IllegalArgumentException ex) {
            remember(new AnalysisJobRecord(jobId, ownerId, op, "FAILED", Map.of("error", ex.getMessage()), start, Instant.now()));
            throw ex;
        }
    }

    private AnalysisJobRecord remember(AnalysisJobRecord job) {
        synchronized (history) {
            history.addLast(job);
            if (history.stream().filter(r -> r.ownerId().equals(job.ownerId())).count() > MAX_HISTORY_PER_OWNER) {
                history.remove(history.stream().filter(r -> r.ownerId().equals(job.ownerId())).findFirst().orElseThrow());
            }
            if (history.size() > MAX_HISTORY) {
                history.removeFirst();
            }
        }
        return job;
    }

    public List<AnalysisJobRecord> historyForOwner(String ownerId) {
        synchronized (history) {
            return history.reversed().stream().filter(r -> r.ownerId().equals(ownerId)).toList();
        }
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
                "operations", OPERATIONS,
                "maxConcurrent", AnalysisGate.MAX_CONCURRENT,
                "maxQueue", AnalysisGate.MAX_WAITING_QUEUE,
                "cachedAt", Instant.now().toString()
        );
        catalogCache.set(new CatalogSnapshot(fresh, now + CACHE_TTL_MS));
        return fresh;
    }

    private Map<String, Object> computeOperation(String op, AnalysisRequest req) {
        Map<String, Object> res = new LinkedHashMap<>();
        if (req.geometry() != null) {
            throw new IllegalArgumentException("This address takes positions only. Send shapes to /openapi/v1/analysis");
        }
        requirePosition(req.lon1(), req.lat1(), "lon1 and lat1");
        if (!"BUFFER".equals(op)) {
            requirePosition(req.lon2(), req.lat2(), "lon2 and lat2");
        }
        double lon2 = req.lon2() != null ? req.lon2() : 0;
        double lat2 = req.lat2() != null ? req.lat2() : 0;
        double radius = Math.clamp(req.radiusMeters() != null ? req.radiusMeters() : DEFAULT_RADIUS_M, 10.0, 50_000.0);

        switch (op) {
            case "BUFFER" -> {
                Geometry circle = calculator.buffer(SHAPES.createPoint(new Coordinate(req.lon1(), req.lat1())), radius);
                Measured measured = calculator.measureResult(circle);
                res.put("radiusMeters", radius);
                res.put("areaSqm", Math.round(measured.areaSqm() * 10.0) / 10.0);
                res.put("perimeterMeters", Math.round(measured.lengthMeters() * 10.0) / 10.0);
                res.put("vertexCount", circle.getNumPoints());
                res.put("geojson", GeoJsonShapes.write(circle));
            }
            case "DISTANCE" -> {
                double dist = haversineMeters(req.lon1(), req.lat1(), lon2, lat2);
                res.put("distanceMeters", Math.round(dist * 100.0) / 100.0);
                res.put("distanceKm", Math.round((dist / 1000.0) * 1000.0) / 1000.0);
            }
            case "AREA_LENGTH" -> {
                Measured box = calculator.measure(box(req.lon1(), req.lat1(), lon2, lat2));
                res.put("widthMeters", Math.round(haversineMeters(req.lon1(), req.lat1(), lon2, req.lat1()) * 100.0) / 100.0);
                res.put("heightMeters", Math.round(haversineMeters(req.lon1(), req.lat1(), req.lon1(), lat2) * 100.0) / 100.0);
                res.put("areaSqm", Math.round(box.areaSqm() * 10.0) / 10.0);
                res.put("perimeterMeters", Math.round(box.lengthMeters() * 100.0) / 100.0);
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
                res.put("clippedAreaSqm", Math.round(calculator.measure(box(minLon, minLat, maxLon, maxLat)).areaSqm() * 10.0) / 10.0);
            }
            case "CENTROID" -> {
                res.put("centroidLon", Math.round(((req.lon1() + lon2) / 2.0) * 1_000_000.0) / 1_000_000.0);
                res.put("centroidLat", Math.round(((req.lat1() + lat2) / 2.0) * 1_000_000.0) / 1_000_000.0);
            }
            default -> throw new IllegalStateException("Not one of OPERATIONS");
        }
        return res;
    }

    private static void requirePosition(Double lon, Double lat, String names) {
        if (lon == null || lat == null || !(Math.abs(lon) <= 180 && Math.abs(lat) <= 85)) {
            throw new IllegalArgumentException(names + " are needed: longitude -180 to 180, latitude -85 to 85");
        }
    }

    /** With the same position twice this is a box without area, which is a fair answer here. */
    private static Geometry box(double lon1, double lat1, double lon2, double lat2) {
        return SHAPES.toGeometry(new Envelope(lon1, lon2, lat1, lat2));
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
