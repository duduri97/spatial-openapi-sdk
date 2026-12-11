package io.github.duduri97.spatial.policy;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Runtime Security/Operations Policy Hot-Swap Engine:
 * - Strictly separates ENFORCED policies (immutable code/unit, non-deletable, change-reason mandatory)
 *   from ADVISORY (display-only) notices.
 * - 30-second TTL cache with immediate invalidation on update + safe config fallback on range/store errors.
 */
@Service
public class RuntimePolicyService {

    public enum PolicyKind {
        ENFORCED, ADVISORY
    }

    public record PolicyDefinition(
            String code,
            PolicyKind kind,
            String unit,
            int defaultValue,
            int minValue,
            int maxValue,
            int currentValue,
            String lastChangeReason,
            Instant updatedAt
    ) {
    }

    public record PolicyAuditEntry(
            String code,
            int previousValue,
            int nextValue,
            String reason,
            Instant changedAt
    ) {
    }

    private record CachedValue(int value, long expiresAtMs) {
    }

    private static final long CACHE_TTL_MS = 30_000L;

    private final Map<String, PolicyDefinition> store = new ConcurrentHashMap<>();
    private final Map<String, CachedValue> cache = new ConcurrentHashMap<>();
    private final List<PolicyAuditEntry> auditLog = new CopyOnWriteArrayList<>();

    public RuntimePolicyService() {
        registerDefault("AUTH_MAX_LOGIN_FAILURES", PolicyKind.ENFORCED, "attempts", 5, 3, 10);
        registerDefault("AUTH_OTP_TTL_SECONDS", PolicyKind.ENFORCED, "seconds", 300, 60, 900);
        registerDefault("AUTH_INIT_PWD_EXPIRE_HOURS", PolicyKind.ENFORCED, "hours", 24, 1, 168);
        registerDefault("PORTAL_MAINTENANCE_NOTICE_DAYS", PolicyKind.ADVISORY, "days", 7, 1, 90);
    }

    private void registerDefault(String code, PolicyKind kind, String unit, int defVal, int min, int max) {
        store.put(code, new PolicyDefinition(code, kind, unit, defVal, min, max, defVal, "bootstrap-default", Instant.now()));
    }

    public int getEffectiveValue(String code, int fallbackDefault) {
        long now = Instant.now().toEpochMilli();
        CachedValue cached = cache.get(code);
        if (cached != null && cached.expiresAtMs() > now) {
            return cached.value();
        }
        PolicyDefinition def = store.get(code);
        if (def == null) {
            return fallbackDefault;
        }
        int val = (def.currentValue() >= def.minValue() && def.currentValue() <= def.maxValue())
                ? def.currentValue()
                : def.defaultValue();
        cache.put(code, new CachedValue(val, now + CACHE_TTL_MS));
        return val;
    }

    public PolicyDefinition updatePolicy(String code, int newValue, String changeReason) {
        PolicyDefinition existing = store.get(code);
        if (existing == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown policy code: " + code);
        }
        if (existing.kind() == PolicyKind.ENFORCED && (changeReason == null || changeReason.isBlank())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Change reason is mandatory for ENFORCED policies");
        }
        if (newValue < existing.minValue() || newValue > existing.maxValue()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Policy value out of allowed bounds [" + existing.minValue() + ", " + existing.maxValue() + "]");
        }
        String safeReason = changeReason == null ? "" : changeReason.trim();
        PolicyDefinition updated = new PolicyDefinition(
                existing.code(), existing.kind(), existing.unit(), existing.defaultValue(),
                existing.minValue(), existing.maxValue(), newValue, safeReason, Instant.now());
        store.put(code, updated);
        cache.remove(code); // Immediate hot-swap invalidation
        auditLog.add(new PolicyAuditEntry(code, existing.currentValue(), newValue, safeReason, updated.updatedAt()));
        return updated;
    }

    public void deletePolicy(String code) {
        PolicyDefinition existing = store.get(code);
        if (existing == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown policy code: " + code);
        }
        if (existing.kind() == PolicyKind.ENFORCED) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ENFORCED policies cannot be deleted");
        }
        store.remove(code);
        cache.remove(code);
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enforced", store.values().stream().filter(p -> p.kind() == PolicyKind.ENFORCED).toList());
        out.put("advisory", store.values().stream().filter(p -> p.kind() == PolicyKind.ADVISORY).toList());
        out.put("auditCount", auditLog.size());
        return out;
    }
}
