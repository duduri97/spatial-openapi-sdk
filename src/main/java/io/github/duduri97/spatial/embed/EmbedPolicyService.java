package io.github.duduri97.spatial.embed;

import io.github.duduri97.spatial.security.SecurityGuardrails;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages:
 * 1. Dynamic CSP frame-ancestors origin allowlists per API key for safe 2D/3D map embedding.
 * 2. Fail-Fast Layer Security Grades (PUBLIC / RESTRICTED / PRIVATE) with 30-second TTL cache
 *    and immediate cache invalidation on policy change so upstream GIS servers are never hit by unauthorized callers.
 */
@Service
public class EmbedPolicyService {

    public enum SecurityGrade {
        PUBLIC, RESTRICTED, PRIVATE
    }

    private record CachedGrade(SecurityGrade grade, long expiresAtEpochMs) {
    }

    private static final long GRADE_CACHE_TTL_MS = 30_000L;

    private final Map<String, List<String>> keyAllowedAncestors = new ConcurrentHashMap<>();
    private final Map<String, SecurityGrade> authoritativeGrades = new ConcurrentHashMap<>();
    private final Map<String, CachedGrade> gradeCache = new ConcurrentHashMap<>();

    public EmbedPolicyService() {
        // Seed demo key & layer grades for clean-room verification
        keyAllowedAncestors.put("demo-spatial-key-2026", List.of("https://duduri97.github.io", "http://localhost:5173"));
        authoritativeGrades.put("spatial:spatial_features", SecurityGrade.PUBLIC);
        authoritativeGrades.put("spatial:subsurface_corridors", SecurityGrade.RESTRICTED);
        authoritativeGrades.put("spatial:classified_vault", SecurityGrade.PRIVATE);
    }

    public String buildDynamicCspHeader(String rawApiKey) {
        String key = SecurityGuardrails.stripCrlf(rawApiKey);
        List<String> origins = keyAllowedAncestors.get(key);
        if (origins == null || origins.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "EMBED_FORBIDDEN: API key has no registered frame-ancestors");
        }
        StringBuilder sb = new StringBuilder("frame-ancestors 'self'");
        for (String origin : origins) {
            sb.append(' ').append(SecurityGuardrails.stripCrlf(origin));
        }
        return sb.toString();
    }

    public void registerEmbedOrigins(String rawApiKey, List<String> allowedOrigins) {
        String key = SecurityGuardrails.stripCrlf(rawApiKey);
        if (key.isBlank() || allowedOrigins == null || allowedOrigins.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "API key and at least one allowed origin are required");
        }
        List<String> sanitized = allowedOrigins.stream()
                .map(SecurityGuardrails::stripCrlf)
                .filter(o -> o.startsWith("https://") || o.startsWith("http://localhost"))
                .toList();
        if (sanitized.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only https:// or http://localhost origins are permitted");
        }
        keyAllowedAncestors.put(key, sanitized);
    }

    public SecurityGrade resolveLayerGrade(String rawLayer) {
        String layer = SecurityGuardrails.stripCrlf(rawLayer);
        long now = Instant.now().toEpochMilli();
        CachedGrade cached = gradeCache.get(layer);
        if (cached != null && cached.expiresAtEpochMs() > now) {
            return cached.grade();
        }
        SecurityGrade grade = authoritativeGrades.getOrDefault(layer, SecurityGrade.PUBLIC);
        gradeCache.put(layer, new CachedGrade(grade, now + GRADE_CACHE_TTL_MS));
        return grade;
    }

    public SecurityGrade updateLayerGrade(String rawLayer, String rawGrade) {
        String layer = SecurityGuardrails.stripCrlf(rawLayer);
        SecurityGrade parsed;
        try {
            parsed = SecurityGrade.valueOf(SecurityGuardrails.stripCrlf(rawGrade).toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Grade must be PUBLIC, RESTRICTED, or PRIVATE");
        }
        authoritativeGrades.put(layer, parsed);
        // Immediate cache invalidation
        gradeCache.remove(layer);
        return parsed;
    }

    public void assertLayerAccessible(String rawLayer, boolean privilegedCaller) {
        SecurityGrade grade = resolveLayerGrade(rawLayer);
        if (grade == SecurityGrade.PRIVATE) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "FAIL_FAST_GRADE_BLOCK: PRIVATE layer cannot be exposed");
        }
        if (grade == SecurityGrade.RESTRICTED && !privilegedCaller) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "FAIL_FAST_GRADE_BLOCK: RESTRICTED layer requires privileged scope");
        }
    }
}
