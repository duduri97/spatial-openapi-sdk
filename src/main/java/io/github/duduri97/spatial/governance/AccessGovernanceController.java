package io.github.duduri97.spatial.governance;

import io.github.duduri97.spatial.governance.RoleProxyAndAccessPolicyService.AccessDecision;
import io.github.duduri97.spatial.governance.RoleProxyAndAccessPolicyService.AccessPolicyRule;
import io.github.duduri97.spatial.governance.RoleProxyAndAccessPolicyService.RoleDelegation;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/v1/governance")
public class AccessGovernanceController {

    private final RoleProxyAndAccessPolicyService governanceService;

    public AccessGovernanceController(RoleProxyAndAccessPolicyService governanceService) {
        this.governanceService = governanceService;
    }

    public record GrantProxyRequest(
            String grantorId,
            String delegateId,
            String roleCode,
            int durationHours,
            String reason
    ) {}

    public record RevokeProxyRequest(String actor, String reason) {}

    public record EvaluatePolicyRequest(
            String clientIp,
            List<String> allowCidrs,
            List<String> blockCidrs,
            boolean enforceBusinessHours,
            int startHourInclusive,
            int endHourExclusive,
            int timezoneOffsetHours
    ) {}

    @PostMapping("/proxies")
    public ResponseEntity<?> grantProxy(@RequestBody GrantProxyRequest req) {
        try {
            RoleDelegation created = governanceService.grantProxy(
                    req.grantorId(), req.delegateId(), req.roleCode(), req.durationHours(), req.reason(), Instant.now());
            return ResponseEntity.status(HttpStatus.CREATED).body(created);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/proxies/{id}/revoke")
    public ResponseEntity<?> revokeProxy(@PathVariable("id") String id, @RequestBody RevokeProxyRequest req) {
        try {
            RoleDelegation revoked = governanceService.revokeProxy(id, req.actor(), req.reason(), Instant.now());
            return ResponseEntity.ok(revoked);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/proxies/effective/{userId}")
    public Map<String, Object> effectiveRoles(@PathVariable("userId") String userId) {
        Set<String> roles = governanceService.resolveEffectiveRoles(userId, Instant.now());
        return Map.of("userId", userId, "effectiveRoles", roles);
    }

    @PostMapping("/access-policy/evaluate")
    public AccessDecision evaluateAccessPolicy(@RequestBody EvaluatePolicyRequest req) {
        AccessPolicyRule rule = new AccessPolicyRule(
                req.allowCidrs(),
                req.blockCidrs(),
                req.enforceBusinessHours(),
                req.startHourInclusive(),
                req.endHourExclusive(),
                req.timezoneOffsetHours()
        );
        return governanceService.evaluateAccessPolicy(req.clientIp(), rule, Instant.now());
    }
}
