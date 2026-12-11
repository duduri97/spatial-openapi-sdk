package io.github.duduri97.spatial.governance;

import io.github.duduri97.spatial.governance.RoleProxyAndAccessPolicyService.AccessPolicyRule;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class RoleProxyAndAccessPolicyTest {

    @Autowired
    private RoleProxyAndAccessPolicyService service;

    @Autowired
    private MockMvc mockMvc;

    @Test
    void roleProxyEnforcesSelfGuardAntiChainingAutoExpiryAndRevocation() {
        Instant t0 = Instant.parse("2026-12-11T09:00:00Z");

        // Self-delegation forbidden
        assertThatThrownBy(() -> service.grantProxy("ops-lead", "ops-lead", "ROLE_PUBLISHER", 24, "self", t0))
                .isInstanceOf(IllegalArgumentException.class);

        // Out-of-bounds TTL forbidden (>14d)
        assertThatThrownBy(() -> service.grantProxy("ops-lead", "ops-deputy", "ROLE_PUBLISHER", 500, "too long", t0))
                .isInstanceOf(IllegalArgumentException.class);

        // Valid 24h delegation
        var d = service.grantProxy("ops-lead", "ops-deputy", "ROLE_PUBLISHER", 24, "Annual leave", t0);
        assertThat(service.resolveEffectiveRoles("ops-deputy", t0.plus(1, ChronoUnit.HOURS)))
                .contains("ROLE_VIEWER", "ROLE_PUBLISHER");

        // Transitive re-delegation by proxy holder forbidden
        assertThatThrownBy(() -> service.grantProxy("ops-deputy", "ops-intern", "ROLE_PUBLISHER", 12, "chain", t0))
                .isInstanceOf(IllegalStateException.class);

        // Auto-expiration after 24h
        assertThat(service.resolveEffectiveRoles("ops-deputy", t0.plus(25, ChronoUnit.HOURS)))
                .doesNotContain("ROLE_PUBLISHER");

        // Explicit revocation revokes immediately and records audit trail
        var revoked = service.revokeProxy(d.delegationId(), "ops-lead", "Returned early", t0.plus(2, ChronoUnit.HOURS));
        assertThat(revoked.revoked()).isTrue();
        assertThat(service.resolveEffectiveRoles("ops-deputy", t0.plus(3, ChronoUnit.HOURS)))
                .doesNotContain("ROLE_PUBLISHER");
        assertThat(service.getAuditLog()).isNotEmpty();
    }

    @Test
    void cidrAndBusinessHoursPolicyEnforcesDenyOverridesAllowAndTimeWindow() {
        // 2026-12-11T04:00:00Z == 13:00 KST (inside 08..20 business hours)
        Instant kstDay = Instant.parse("2026-12-11T04:00:00Z");
        // 2026-12-11T14:00:00Z == 23:00 KST (outside 08..20 business hours)
        Instant kstNight = Instant.parse("2026-12-11T14:00:00Z");

        var rule = new AccessPolicyRule(
                List.of("10.20.0.0/16", "192.168.10.0/24"),
                List.of("10.20.99.5/32"),
                true, 8, 20, 9);

        var ok = service.evaluateAccessPolicy("10.20.1.42", rule, kstDay);
        assertThat(ok.allowed()).isTrue();
        assertThat(ok.reasonCode()).isEqualTo("ALLOWED");
        assertThat(ok.matchedCidr()).isEqualTo("10.20.0.0/16");

        // Blocklist overrides allowlist
        var blocked = service.evaluateAccessPolicy("10.20.99.5", rule, kstDay);
        assertThat(blocked.allowed()).isFalse();
        assertThat(blocked.reasonCode()).isEqualTo("DENIED_BLOCKLIST");

        // Outside CIDR
        var outside = service.evaluateAccessPolicy("172.16.0.10", rule, kstDay);
        assertThat(outside.allowed()).isFalse();
        assertThat(outside.reasonCode()).isEqualTo("DENIED_OUTSIDE_CIDR");

        // Outside business hours
        var afterHours = service.evaluateAccessPolicy("10.20.1.42", rule, kstNight);
        assertThat(afterHours.allowed()).isFalse();
        assertThat(afterHours.reasonCode()).isEqualTo("DENIED_OUTSIDE_HOURS");

        // Malformed IP
        var badIp = service.evaluateAccessPolicy("999.1.2.3", rule, kstDay);
        assertThat(badIp.allowed()).isFalse();
        assertThat(badIp.reasonCode()).isEqualTo("INVALID_IP");
    }

    @Test
    void governanceHttpEndpointsHandleGrantEffectiveRevokeAndPolicyEvaluation() throws Exception {
        String grantBody = """
                {"grantorId":"ops-lead","delegateId":"ops-temp","roleCode":"ROLE_APPROVER","durationHours":12,"reason":"Shift handoff"}
                """;
        var res = mockMvc.perform(post("/api/v1/governance/proxies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(grantBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.roleCode").value("ROLE_APPROVER"))
                .andReturn();

        String body = res.getResponse().getContentAsString();
        String id = body.replaceAll(".*\"delegationId\":\"([^\"]+)\".*", "$1");

        mockMvc.perform(get("/api/v1/governance/proxies/effective/ops-temp"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveRoles[0]").value("ROLE_APPROVER"));

        mockMvc.perform(post("/api/v1/governance/proxies/" + id + "/revoke")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"actor\":\"ops-lead\",\"reason\":\"Done\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revoked").value(true));

        mockMvc.perform(post("/api/v1/governance/proxies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"grantorId\":\"ops-lead\",\"delegateId\":\"ops-lead\",\"roleCode\":\"ROLE_APPROVER\",\"durationHours\":12}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/governance/proxies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"grantorId\":\"ops-deputy\",\"delegateId\":\"ops-temp\",\"roleCode\":\"ROLE_APPROVER\",\"durationHours\":12}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/governance/access-policy/evaluate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clientIp\":\"10.20.5.7\",\"allowCidrs\":[\"10.20.0.0/16\"],\"blockCidrs\":[],\"enforceBusinessHours\":false,\"startHourInclusive\":8,\"endHourExclusive\":20,\"timezoneOffsetHours\":9}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.allowed").value(true))
                .andExpect(jsonPath("$.reasonCode").value("ALLOWED"));
    }
}
