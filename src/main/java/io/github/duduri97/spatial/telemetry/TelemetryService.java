package io.github.duduri97.spatial.telemetry;

import io.github.duduri97.spatial.monitor.RealtimeEventStreamService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Aggregates cookieless portfolio visit counts, active dwell time (tab-visible seconds),
 * feature interaction breakdown, and referrer hosts for weekly/monthly growth feedback.
 */
@Service
public class TelemetryService {

    private static final int MAX_DWELL_SECONDS = 86_400;
    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC);

    private final TelemetryEventRepository repo;
    private final RealtimeEventStreamService streamService;

    public TelemetryService(TelemetryEventRepository repo, RealtimeEventStreamService streamService) {
        this.repo = repo;
        this.streamService = streamService;
    }

    public record TelemetryEventRequest(
            String sessionId,
            String appId,
            String eventType,
            String featureKey,
            String pagePath,
            String referrer,
            Integer activeDwellSec
    ) {
    }

    public record TelemetrySummary(
            int windowDays,
            long totalEvents,
            long pageViews,
            long uniqueSessions,
            double avgActiveDwellSec,
            double medianActiveDwellSec,
            long totalInteractions,
            Map<String, Long> topFeatures,
            Map<String, Long> topReferrers,
            Map<String, Long> dailySessions
    ) {
    }

    @Transactional
    public TelemetryEvent recordEvent(TelemetryEventRequest req) {
        String sessionId = sanitize(req.sessionId(), 64, "anon-session");
        String appId = sanitize(req.appId(), 48, "realtime-3d-twin");
        String eventType = sanitize(req.eventType(), 32, "INTERACTION").toUpperCase(Locale.ROOT);
        String featureKey = sanitize(req.featureKey(), 64, "general");
        String pagePath = sanitizePath(req.pagePath());
        String referrerHost = extractHost(req.referrer());
        int dwell = req.activeDwellSec() == null ? 0 : Math.max(0, Math.min(MAX_DWELL_SECONDS, req.activeDwellSec()));

        TelemetryEvent saved = repo.save(new TelemetryEvent(
                sessionId, appId, eventType, featureKey, pagePath, referrerHost, dwell, Instant.now()));

        if ("PAGE_VIEW".equals(eventType)) {
            streamService.publish("TELEMETRY_PAGE_VIEW", "INFO", appId,
                    "Visit on " + pagePath + " (ref=" + referrerHost + ")");
        }
        return saved;
    }

    @Transactional(readOnly = true)
    public TelemetrySummary summarize(int rawDays) {
        int days = Math.max(1, Math.min(365, rawDays));
        Instant since = Instant.now().minus(days, ChronoUnit.DAYS);
        List<TelemetryEvent> events = repo.findByCreatedAtAfterOrderByCreatedAtAsc(since);

        long pageViews = 0;
        long interactions = 0;
        Map<String, Integer> maxDwellBySession = new HashMap<>();
        Map<String, Long> featureCounts = new HashMap<>();
        Map<String, Long> referrerCounts = new HashMap<>();
        Map<String, Set<String>> sessionsByDay = new LinkedHashMap<>();

        for (TelemetryEvent e : events) {
            String day = DAY_FMT.format(e.getCreatedAt());
            sessionsByDay.computeIfAbsent(day, k -> new HashSet<>()).add(e.getSessionId());
            maxDwellBySession.merge(e.getSessionId(), e.getActiveDwellSec(), Math::max);

            if ("PAGE_VIEW".equals(e.getEventType())) {
                pageViews++;
                referrerCounts.merge(e.getReferrerHost(), 1L, Long::sum);
            } else if ("INTERACTION".equals(e.getEventType())) {
                interactions++;
                featureCounts.merge(e.getFeatureKey(), 1L, Long::sum);
            }
        }

        List<Integer> dwells = new ArrayList<>(maxDwellBySession.values());
        dwells.sort(Comparator.naturalOrder());
        double avgDwell = dwells.isEmpty()
                ? 0.0
                : dwells.stream().mapToInt(Integer::intValue).average().orElse(0.0);
        double medianDwell = 0.0;
        if (!dwells.isEmpty()) {
            int mid = dwells.size() / 2;
            medianDwell = (dwells.size() % 2 == 1)
                    ? dwells.get(mid)
                    : (dwells.get(mid - 1) + dwells.get(mid)) / 2.0;
        }

        Map<String, Long> dailySessions = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> entry : sessionsByDay.entrySet()) {
            dailySessions.put(entry.getKey(), (long) entry.getValue().size());
        }

        return new TelemetrySummary(
                days,
                events.size(),
                pageViews,
                maxDwellBySession.size(),
                Math.round(avgDwell * 10.0) / 10.0,
                Math.round(medianDwell * 10.0) / 10.0,
                interactions,
                sortTop(featureCounts, 10),
                sortTop(referrerCounts, 10),
                dailySessions
        );
    }

    @Transactional(readOnly = true)
    public String toMarkdownReport(int rawDays) {
        TelemetrySummary s = summarize(rawDays);
        StringBuilder sb = new StringBuilder();
        sb.append("### Telemetry Summary (Last ").append(s.windowDays()).append(" Days)\n\n");
        sb.append("| Metric | Value |\n|---|---|\n");
        sb.append("| Page Views | ").append(s.pageViews()).append(" |\n");
        sb.append("| Unique Sessions | ").append(s.uniqueSessions()).append(" |\n");
        sb.append("| Avg Active Dwell | ").append(s.avgActiveDwellSec()).append("s |\n");
        sb.append("| Median Active Dwell | ").append(s.medianActiveDwellSec()).append("s |\n");
        sb.append("| Feature Interactions | ").append(s.totalInteractions()).append(" |\n\n");
        sb.append("**Top Features**: ")
                .append(s.topFeatures().isEmpty() ? "(none)" : s.topFeatures().toString())
                .append("\n\n**Top Referrers**: ")
                .append(s.topReferrers().isEmpty() ? "(direct)" : s.topReferrers().toString())
                .append("\n");
        return sb.toString();
    }

    private static Map<String, Long> sortTop(Map<String, Long> source, int limit) {
        Map<String, Long> out = new LinkedHashMap<>();
        source.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .limit(limit)
                .forEach(e -> out.put(e.getKey(), e.getValue()));
        return out;
    }

    private static String sanitize(String raw, int maxLen, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String cleaned = raw.replaceAll("[\\p{Cntrl}]", "").trim();
        if (cleaned.isEmpty()) {
            return fallback;
        }
        return cleaned.length() > maxLen ? cleaned.substring(0, maxLen) : cleaned;
    }

    private static String sanitizePath(String raw) {
        String s = sanitize(raw, 160, "/");
        int q = s.indexOf('?');
        return q >= 0 ? s.substring(0, q) : s;
    }

    private static String extractHost(String rawRef) {
        if (rawRef == null || rawRef.isBlank()) {
            return "direct";
        }
        try {
            URI uri = URI.create(rawRef.trim());
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return sanitize(rawRef, 120, "direct");
            }
            return host.toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException ex) {
            return "direct";
        }
    }
}
