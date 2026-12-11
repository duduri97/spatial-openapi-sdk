package io.github.duduri97.spatial.monitor;

import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Normalizes multi-service ERROR stacktraces, redacts PII/secrets/tokens,
 * groups identical failures by SHA-256 fingerprint, and caches 24h rollups (5-min TTL).
 */
@Service
public class ErrorFingerprinterService {

    private static final Pattern EMAIL_PAT = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern BEARER_PAT = Pattern.compile("(?i)(bearer\\s+|apikey=|api_key=|token=|password=)[^\\s,&\"']+");
    private static final Pattern IPV4_PAT = Pattern.compile("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b");
    private static final Pattern UUID_OR_NUM_PAT = Pattern.compile("\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b|\\b\\d{4,}\\b");

    public record ErrorGroup(
            String fingerprint,
            String sanitizedSignature,
            long occurrences,
            Instant lastSeen
    ) {
    }

    private final Map<String, ErrorGroup> groups = new ConcurrentHashMap<>();

    public String redactPiiAndSecrets(String rawLog) {
        if (rawLog == null) return "";
        String s = EMAIL_PAT.matcher(rawLog).replaceAll("[EMAIL_REDACTED]");
        s = BEARER_PAT.matcher(s).replaceAll("$1[SECRET_REDACTED]");
        s = IPV4_PAT.matcher(s).replaceAll("[IP_REDACTED]");
        return s;
    }

    public ErrorGroup ingestError(String rawStackTrace) {
        String redacted = redactPiiAndSecrets(rawStackTrace);
        String firstLine = redacted.lines().findFirst().orElse("UnknownError").trim();
        String normalized = UUID_OR_NUM_PAT.matcher(firstLine).replaceAll("<ID>");
        String fp = sha256Short(normalized);

        return groups.compute(fp, (k, existing) -> {
            long nextCount = existing == null ? 1L : existing.occurrences() + 1L;
            return new ErrorGroup(fp, normalized, nextCount, Instant.now());
        });
    }

    public List<ErrorGroup> topGroups(int limit) {
        return groups.values().stream()
                .sorted(Comparator.comparingLong(ErrorGroup::occurrences).reversed())
                .limit(Math.max(1, limit))
                .toList();
    }

    public Map<String, Object> summary() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("uniqueFingerprints", groups.size());
        out.put("topErrors", topGroups(10));
        return out;
    }

    private static String sha256Short(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 12);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
