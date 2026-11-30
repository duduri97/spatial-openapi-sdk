package io.github.duduri97.spatial.monitor;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Central clean-room Activity, Security Block & Operational Health monitoring service:
 * - Bounded cardinality maps & O(1)-guarded deque to prevent heap exhaustion
 * - Deduplicates client beacons (PAGE_VIEW, CLICK, DWELL, EXPORT)
 * - Clusters error messages with automatic PII/credential masking
 */
@Service
public class ActivityMonitorService {

    private static final int MAX_FORENSIC_EVENTS = 500;
    private static final int MAX_DEDUP_CACHE = 5_000;
    private static final int MAX_TRACKED_KEYS = 500;
    private static final Pattern EMAIL_PATTERN = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern SECRET_PATTERN = Pattern.compile(
            "(?i)(spk_[A-Za-z0-9]+|bearer\\s+[A-Za-z0-9._~+/=-]+|(?:api[_-]?key|token|secret|password)=[^&\\s]+)");
    private static final Pattern HEX_OR_NUM = Pattern.compile("(@[0-9a-fA-F]{4,}|\\b\\d{2,}\\b)");

    public record BeaconRequest(
            @NotBlank @Size(max = 64) String eventId,
            @NotBlank @Size(max = 24) String eventType,
            @NotBlank @Size(max = 80) String screenName,
            @Size(max = 64) String targetLayer,
            @Min(0) @Max(86_400_000) long durationMs,
            @Size(max = 64) String sessionUser
    ) {}

    public record ForensicEventDto(
            String requestId,
            String timestamp,
            String channel,
            String actor,
            String eventType,
            String httpMethod,
            String path,
            String operationName,
            String targetId,
            int httpStatus,
            long durationMs
    ) {}

    public record BucketCount(String label, long count) {}

    public record ErrorClusterDto(String signature, long count, String lastSeen) {}

    public record DashboardResponse(
            long totalRawEvents,
            long retainedForensicEvents,
            double detailPrunePercent,
            long uniqueActors,
            double avgDwellSeconds,
            long securityBlockCount,
            List<BucketCount> hourlyHistogram,
            List<BucketCount> statusDistribution,
            List<BucketCount> topOperations,
            List<BucketCount> topSpatialTargets,
            List<ErrorClusterDto> errorClusters,
            List<ForensicEventDto> recentEvents
    ) {}

    private final AtomicLong totalRawCounter = new AtomicLong();
    private final AtomicLong prunedNoiseCounter = new AtomicLong();
    private final AtomicLong totalDwellMs = new AtomicLong();
    private final AtomicLong dwellEvents = new AtomicLong();
    private final AtomicInteger forensicCount = new AtomicInteger();
    private final long[] hourlyBuckets = new long[24];

    private final Map<String, Instant> dedupCache = new ConcurrentHashMap<>();
    private final Set<String> uniqueActors = ConcurrentHashMap.newKeySet();
    private final Map<String, AtomicLong> statusCounts = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> operationCounts = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> targetCounts = new ConcurrentHashMap<>();
    private final Map<String, ErrorClusterState> errorClusters = new ConcurrentHashMap<>();
    private final Deque<ForensicEventDto> forensicTimeline = new ConcurrentLinkedDeque<>();

    private static final class ErrorClusterState {
        final AtomicLong count = new AtomicLong();
        volatile String lastSeen = Instant.now().toString();
    }

    public ActivityMonitorService() {
        seedInitialOperationalBaseline();
    }

    public boolean ingestBeacon(BeaconRequest req) {
        String actor = (req.sessionUser() == null || req.sessionUser().isBlank())
                ? "viewer-anon" : sanitizeActor(req.sessionUser());
        String dedupKey = actor + ":" + req.eventId();

        if (dedupCache.size() >= MAX_DEDUP_CACHE) {
            dedupCache.clear();
        }
        if (dedupCache.putIfAbsent(dedupKey, Instant.now()) != null) {
            return false;
        }

        totalRawCounter.incrementAndGet();
        trackActorBounded(actor);
        recordHourBucket(Instant.now());

        String type = req.eventType().trim().toUpperCase();
        if ("DWELL".equals(type) && req.durationMs() > 0) {
            totalDwellMs.addAndGet(req.durationMs());
            dwellEvents.incrementAndGet();
        }
        if (req.targetLayer() != null && !req.targetLayer().isBlank()) {
            incrementBounded(targetCounts, req.targetLayer().trim().toUpperCase());
        }
        incrementBounded(operationCounts, req.screenName().trim());
        statusCounts.computeIfAbsent("2xx", k -> new AtomicLong()).incrementAndGet();

        appendForensic(new ForensicEventDto(
                "bcn-" + Math.abs(dedupKey.hashCode()),
                Instant.now().toString(),
                "WEB_VIEWER",
                actor,
                type,
                "POST",
                "/viewer/" + req.screenName().toLowerCase().replace(' ', '-'),
                req.screenName(),
                req.targetLayer() == null || req.targetLayer().isBlank() ? "-" : req.targetLayer(),
                200,
                req.durationMs()
        ));
        return true;
    }

    public void recordApiAccess(
            String requestId,
            String maskedActor,
            String method,
            String path,
            String targetLayer,
            int status,
            long latencyMs,
            String errorMessage) {
        totalRawCounter.incrementAndGet();
        String safeActor = (maskedActor == null || maskedActor.isBlank()) ? "anonymous" : sanitizeActor(maskedActor);
        trackActorBounded(safeActor);
        recordHourBucket(Instant.now());

        var meta = PathOperationCatalog.resolve(path);
        incrementBounded(operationCounts, meta.operationName());

        String statusGroup = status >= 500 ? "5xx" : status >= 400 ? "4xx" : "2xx";
        statusCounts.computeIfAbsent(statusGroup, k -> new AtomicLong()).incrementAndGet();

        if (status < 400 && targetLayer != null && !targetLayer.isBlank()) {
            incrementBounded(targetCounts, targetLayer.trim().toUpperCase());
        }

        if (status >= 400 && errorMessage != null && !errorMessage.isBlank()) {
            recordMaskedError(status + " " + meta.operationName() + " — " + errorMessage);
        }

        boolean keepForensic = !"GET".equalsIgnoreCase(method)
                || status >= 400
                || (targetLayer != null && !targetLayer.isBlank() && !path.startsWith("/geoserver/"));

        if (!keepForensic) {
            prunedNoiseCounter.incrementAndGet();
            return;
        }

        appendForensic(new ForensicEventDto(
                requestId == null ? "req-local" : requestId,
                Instant.now().toString(),
                "OPENAPI",
                safeActor,
                status >= 400 ? "SECURITY_BLOCK" : "API_CALL",
                method,
                path,
                meta.operationName(),
                targetLayer == null || targetLayer.isBlank() ? "-" : targetLayer,
                status,
                latencyMs
        ));
    }

    public void recordMaskedError(String rawError) {
        String masked = maskSensitive(rawError);
        String key = (errorClusters.containsKey(masked) || errorClusters.size() < MAX_TRACKED_KEYS)
                ? masked : "[OTHER_MASKED_ERRORS]";
        ErrorClusterState state = errorClusters.computeIfAbsent(key, k -> new ErrorClusterState());
        state.count.incrementAndGet();
        state.lastSeen = Instant.now().toString();
    }

    public String maskSensitive(String raw) {
        if (raw == null) return "";
        String s = EMAIL_PATTERN.matcher(raw).replaceAll("***@***");
        s = SECRET_PATTERN.matcher(s).replaceAll("[REDACTED_CREDENTIAL]");
        s = HEX_OR_NUM.matcher(s).replaceAll("#");
        return s.length() > 140 ? s.substring(0, 140) + "..." : s;
    }

    public DashboardResponse getDashboard(String channelFilter, String statusFilter, String keyword) {
        long raw = totalRawCounter.get();
        long pruned = prunedNoiseCounter.get();
        long retained = Math.max(0L, raw - pruned);
        double prunePct = raw == 0 ? 0.0 : Math.round((pruned * 1000.0) / raw) / 10.0;

        long dCount = dwellEvents.get();
        double avgDwellSec = dCount == 0 ? 0.0 : Math.round((totalDwellMs.get() / 1000.0 / dCount) * 10.0) / 10.0;
        long blocks = statusCounts.getOrDefault("4xx", new AtomicLong()).get()
                + statusCounts.getOrDefault("5xx", new AtomicLong()).get();

        List<BucketCount> hours = new ArrayList<>(24);
        synchronized (hourlyBuckets) {
            for (int h = 0; h < 24; h++) {
                hours.add(new BucketCount(String.format("%02d시", h), hourlyBuckets[h]));
            }
        }

        List<BucketCount> statuses = List.of(
                new BucketCount("2xx 정상", statusCounts.getOrDefault("2xx", new AtomicLong()).get()),
                new BucketCount("4xx 인증·쿼터 차단", statusCounts.getOrDefault("4xx", new AtomicLong()).get()),
                new BucketCount("5xx 서버 오류", statusCounts.getOrDefault("5xx", new AtomicLong()).get())
        );

        List<ForensicEventDto> filtered = forensicTimeline.stream()
                .filter(e -> channelFilter == null || channelFilter.isBlank() || "ALL".equalsIgnoreCase(channelFilter)
                        || e.channel().equalsIgnoreCase(channelFilter))
                .filter(e -> matchesStatus(e.httpStatus(), statusFilter))
                .filter(e -> matchesKeyword(e, keyword))
                .limit(100)
                .toList();

        List<ErrorClusterDto> clusters = errorClusters.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue().count.get(), a.getValue().count.get()))
                .limit(10)
                .map(e -> new ErrorClusterDto(e.getKey(), e.getValue().count.get(), e.getValue().lastSeen))
                .toList();

        return new DashboardResponse(
                raw,
                retained,
                prunePct,
                uniqueActors.size(),
                avgDwellSec,
                blocks,
                hours,
                statuses,
                topWithOther(operationCounts, 6),
                topWithOther(targetCounts, 5),
                clusters,
                filtered
        );
    }

    private void trackActorBounded(String actor) {
        if (uniqueActors.contains(actor) || uniqueActors.size() < MAX_TRACKED_KEYS) {
            uniqueActors.add(actor);
        }
    }

    private void incrementBounded(Map<String, AtomicLong> map, String key) {
        String safeKey = (map.containsKey(key) || map.size() < MAX_TRACKED_KEYS) ? key : "기타 (Other)";
        map.computeIfAbsent(safeKey, k -> new AtomicLong()).incrementAndGet();
    }

    private List<BucketCount> topWithOther(Map<String, AtomicLong> source, int topN) {
        long total = source.values().stream().mapToLong(AtomicLong::get).sum();
        List<Map.Entry<String, Long>> sorted = source.entrySet().stream()
                .filter(e -> !"기타 (Other)".equals(e.getKey()))
                .map(e -> Map.entry(e.getKey(), e.getValue().get()))
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .toList();

        List<BucketCount> result = new ArrayList<>();
        long topSum = 0;
        for (int i = 0; i < Math.min(topN, sorted.size()); i++) {
            result.add(new BucketCount(sorted.get(i).getKey(), sorted.get(i).getValue()));
            topSum += sorted.get(i).getValue();
        }
        if (total > topSum) {
            result.add(new BucketCount("기타 (Other)", total - topSum));
        }
        return result;
    }

    private boolean matchesStatus(int status, String filter) {
        if (filter == null || filter.isBlank() || "ALL".equalsIgnoreCase(filter)) return true;
        return switch (filter.toUpperCase()) {
            case "2XX" -> status >= 200 && status < 300;
            case "4XX", "BLOCK" -> status >= 400 && status < 500;
            case "5XX" -> status >= 500;
            default -> true;
        };
    }

    private boolean matchesKeyword(ForensicEventDto e, String kw) {
        if (kw == null || kw.isBlank()) return true;
        String q = kw.trim().toLowerCase();
        return e.actor().toLowerCase().contains(q)
                || e.operationName().toLowerCase().contains(q)
                || e.path().toLowerCase().contains(q)
                || e.targetId().toLowerCase().contains(q)
                || e.requestId().toLowerCase().contains(q);
    }

    private void appendForensic(ForensicEventDto dto) {
        forensicTimeline.addFirst(dto);
        if (forensicCount.incrementAndGet() > MAX_FORENSIC_EVENTS) {
            if (forensicTimeline.pollLast() != null) {
                forensicCount.decrementAndGet();
            }
        }
    }

    private void recordHourBucket(Instant ts) {
        int hour = ZonedDateTime.ofInstant(ts, ZoneId.of("Asia/Seoul")).getHour();
        synchronized (hourlyBuckets) {
            hourlyBuckets[hour]++;
        }
    }

    private String sanitizeActor(String actor) {
        String masked = SECRET_PATTERN.matcher(actor).replaceAll("key-***");
        masked = EMAIL_PATTERN.matcher(masked).replaceAll("***@***");
        return masked.length() > 32 ? masked.substring(0, 32) : masked;
    }

    private void seedInitialOperationalBaseline() {
        totalRawCounter.set(120);
        prunedNoiseCounter.set(90);
        totalDwellMs.set(148_000);
        dwellEvents.set(4);
        uniqueActors.addAll(List.of("demo-s***", "ops-admin", "gis-analyst"));
        synchronized (hourlyBuckets) {
            long[] sample = {2, 1, 0, 0, 1, 2, 4, 7, 12, 16, 14, 11, 9, 13, 10, 8, 5, 3, 1, 1, 0, 0, 0, 0};
            System.arraycopy(sample, 0, hourlyBuckets, 0, 24);
        }
        statusCounts.put("2xx", new AtomicLong(113));
        statusCounts.put("4xx", new AtomicLong(6));
        statusCounts.put("5xx", new AtomicLong(1));

        operationCounts.put("OGC WMS 2D 지도 타일/피처", new AtomicLong(68));
        operationCounts.put("좌표계 변환 (CRS Transform)", new AtomicLong(24));
        operationCounts.put("레이어 GeoJSON 조회", new AtomicLong(15));
        operationCounts.put("반경 공간피처 검색", new AtomicLong(8));
        operationCounts.put("2D·3D 분할 관제 화면", new AtomicLong(5));

        targetCounts.put("LANDMARK", new AtomicLong(22));
        targetCounts.put("SENSOR", new AtomicLong(19));
        targetCounts.put("PARK", new AtomicLong(9));
        targetCounts.put("TRANSIT", new AtomicLong(7));

        recordMaskedError("429 OpenAPI Quota Exceeded for key spk_91ab23cd99ef by user@example.com");
        recordMaskedError("401 Invalid API Key on /openapi/v1/features/nearby?apiKey=secret123");

        appendForensic(new ForensicEventDto("req-seed-01", Instant.now().minusSeconds(180).toString(),
                "OPENAPI", "demo-s***", "API_CALL", "GET", "/openapi/v1/features/geojson",
                "레이어 GeoJSON 조회", "SENSOR", 200, 14));
        appendForensic(new ForensicEventDto("req-seed-02", Instant.now().minusSeconds(95).toString(),
                "OPENAPI", "invalid-key", "SECURITY_BLOCK", "GET", "/openapi/v1/transform",
                "좌표계 변환 (CRS Transform)", "-", 401, 2));
        appendForensic(new ForensicEventDto("req-seed-03", Instant.now().minusSeconds(40).toString(),
                "WEB_VIEWER", "gis-analyst", "DWELL", "POST", "/viewer/split-twin",
                "2D·3D 분할 관제 화면", "EQ-02-0014", 200, 38_000));
    }
}
