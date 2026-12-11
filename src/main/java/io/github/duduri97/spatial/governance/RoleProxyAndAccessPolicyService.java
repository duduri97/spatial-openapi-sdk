package io.github.duduri97.spatial.governance;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Clean-room Enterprise Access Governance Engine:
 * 1) Temporary Role Proxy Delegation (RoleProxy): time-bounded authority delegation
 *    with self-delegation guard, anti-chained-delegation guard, auto-expiry, and audit revocation.
 * 2) Dynamic IPv4 CIDR & Business-Hours Access Policy: deny-overrides-allow CIDR bitmask matching
 *    and time-window enforcement.
 */
@Service
public class RoleProxyAndAccessPolicyService {

    public static final int MAX_DELEGATION_HOURS = 14 * 24; // 14 days max

    public record RoleDelegation(
            String delegationId,
            String grantorId,
            String delegateId,
            String roleCode,
            String reason,
            Instant grantedAt,
            Instant expiresAt,
            boolean revoked,
            String revokedBy,
            String revokeReason
    ) {
        public boolean isActiveAt(Instant now) {
            return !revoked && now.isBefore(expiresAt);
        }
    }

    public record DelegationAudit(
            String delegationId,
            String action,
            String actor,
            String detail,
            Instant timestamp
    ) {}

    public record AccessPolicyRule(
            List<String> allowCidrs,
            List<String> blockCidrs,
            boolean enforceBusinessHours,
            int startHourInclusive,
            int endHourExclusive,
            int timezoneOffsetHours
    ) {}

    public record AccessDecision(
            boolean allowed,
            String reasonCode,
            String clientIp,
            String matchedCidr,
            int evaluatedHour
    ) {}

    private final Map<String, Set<String>> nativeRoles = new ConcurrentHashMap<>();
    private final Map<String, RoleDelegation> delegations = new ConcurrentHashMap<>();
    private final List<DelegationAudit> auditLog = new CopyOnWriteArrayList<>();

    public RoleProxyAndAccessPolicyService() {
        // Seed baseline operator native roles for out-of-the-box API exploration
        assignNativeRole("ops-lead", "ROLE_PUBLISHER");
        assignNativeRole("ops-lead", "ROLE_APPROVER");
        assignNativeRole("ops-deputy", "ROLE_VIEWER");
    }

    public void assignNativeRole(String userId, String roleCode) {
        nativeRoles.computeIfAbsent(userId, k -> ConcurrentHashMap.newKeySet()).add(roleCode);
    }

    public RoleDelegation grantProxy(
            String grantorId,
            String delegateId,
            String roleCode,
            int durationHours,
            String reason,
            Instant now
    ) {
        if (grantorId == null || grantorId.isBlank() || delegateId == null || delegateId.isBlank()) {
            throw new IllegalArgumentException("grantorId and delegateId are required");
        }
        if (grantorId.equalsIgnoreCase(delegateId)) {
            throw new IllegalArgumentException("Self-delegation is forbidden");
        }
        if (roleCode == null || roleCode.isBlank()) {
            throw new IllegalArgumentException("roleCode is required");
        }
        if (durationHours < 1 || durationHours > MAX_DELEGATION_HOURS) {
            throw new IllegalArgumentException("durationHours must be between 1 and " + MAX_DELEGATION_HOURS);
        }

        // Prevent transitive re-delegation: grantor MUST hold role natively, not via another proxy
        Set<String> grantorNative = nativeRoles.getOrDefault(grantorId, Set.of());
        if (!grantorNative.contains(roleCode)) {
            throw new IllegalStateException("Grantor does not natively own role " + roleCode + " (chained re-delegation forbidden)");
        }

        String id = "prx-" + UUID.randomUUID().toString().substring(0, 8);
        Instant expires = now.plus(durationHours, ChronoUnit.HOURS);
        String cleanReason = (reason == null || reason.isBlank()) ? "Scheduled coverage" : reason.trim();
        RoleDelegation created = new RoleDelegation(
                id, grantorId, delegateId, roleCode, cleanReason, now, expires, false, null, null);
        delegations.put(id, created);
        auditLog.add(new DelegationAudit(id, "GRANT", grantorId,
                delegateId + " granted " + roleCode + " for " + durationHours + "h (" + cleanReason + ")", now));
        return created;
    }

    public RoleDelegation revokeProxy(String delegationId, String actor, String revokeReason, Instant now) {
        RoleDelegation existing = delegations.get(delegationId);
        if (existing == null) {
            throw new IllegalArgumentException("Delegation not found: " + delegationId);
        }
        if (existing.revoked()) {
            return existing;
        }
        String cleanReason = (revokeReason == null || revokeReason.isBlank()) ? "Manual revocation" : revokeReason.trim();
        RoleDelegation updated = new RoleDelegation(
                existing.delegationId(), existing.grantorId(), existing.delegateId(), existing.roleCode(),
                existing.reason(), existing.grantedAt(), existing.expiresAt(), true, actor, cleanReason);
        delegations.put(delegationId, updated);
        auditLog.add(new DelegationAudit(delegationId, "REVOKE", actor, cleanReason, now));
        return updated;
    }

    public Set<String> resolveEffectiveRoles(String userId, Instant now) {
        Set<String> effective = new LinkedHashSet<>(nativeRoles.getOrDefault(userId, Set.of()));
        for (RoleDelegation d : delegations.values()) {
            if (d.delegateId().equals(userId) && d.isActiveAt(now)) {
                effective.add(d.roleCode());
            }
        }
        return effective;
    }

    public List<DelegationAudit> getAuditLog() {
        return new ArrayList<>(auditLog);
    }

    /**
     * Evaluates IPv4 CIDR allow/block policy (blocklist always overrides allowlist) + optional business hours.
     */
    public AccessDecision evaluateAccessPolicy(String clientIp, AccessPolicyRule rule, Instant now) {
        Integer ipInt = parseIpv4(clientIp);
        if (ipInt == null) {
            return new AccessDecision(false, "INVALID_IP", String.valueOf(clientIp), null, -1);
        }

        ZoneOffset offset = ZoneOffset.ofHours(Math.max(-12, Math.min(14, rule.timezoneOffsetHours())));
        int localHour = ZonedDateTime.ofInstant(now, offset).getHour();

        // 1. Deny-list always overrides allow-list
        if (rule.blockCidrs() != null) {
            for (String cidr : rule.blockCidrs()) {
                if (matchesCidr(ipInt, cidr)) {
                    return new AccessDecision(false, "DENIED_BLOCKLIST", clientIp, cidr, localHour);
                }
            }
        }

        // 2. Allow-list check (if configured non-empty)
        String matchedAllow = "ANY";
        if (rule.allowCidrs() != null && !rule.allowCidrs().isEmpty()) {
            matchedAllow = null;
            for (String cidr : rule.allowCidrs()) {
                if (matchesCidr(ipInt, cidr)) {
                    matchedAllow = cidr;
                    break;
                }
            }
            if (matchedAllow == null) {
                return new AccessDecision(false, "DENIED_OUTSIDE_CIDR", clientIp, null, localHour);
            }
        }

        // 3. Business hours check
        if (rule.enforceBusinessHours()) {
            if (localHour < rule.startHourInclusive() || localHour >= rule.endHourExclusive()) {
                return new AccessDecision(false, "DENIED_OUTSIDE_HOURS", clientIp, matchedAllow, localHour);
            }
        }

        return new AccessDecision(true, "ALLOWED", clientIp, matchedAllow, localHour);
    }

    static Integer parseIpv4(String ip) {
        if (ip == null || ip.isBlank()) return null;
        String[] parts = ip.trim().split("\\.", -1);
        if (parts.length != 4) return null;
        int result = 0;
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) return null;
            int octet;
            try {
                octet = Integer.parseInt(p);
            } catch (NumberFormatException e) {
                return null;
            }
            if (octet < 0 || octet > 255) return null;
            result = (result << 8) | octet;
        }
        return result;
    }

    static boolean matchesCidr(int ipInt, String cidr) {
        if (cidr == null || cidr.isBlank()) return false;
        String[] parts = cidr.trim().split("/", -1);
        Integer baseIp = parseIpv4(parts[0]);
        if (baseIp == null) return false;
        int prefix = 32;
        if (parts.length == 2) {
            try {
                prefix = Integer.parseInt(parts[1]);
            } catch (NumberFormatException e) {
                return false;
            }
        } else if (parts.length > 2) {
            return false;
        }
        if (prefix < 0 || prefix > 32) return false;
        int mask = prefix == 0 ? 0 : (int) (0xFFFFFFFFL << (32 - prefix));
        return (ipInt & mask) == (baseIp & mask);
    }
}
