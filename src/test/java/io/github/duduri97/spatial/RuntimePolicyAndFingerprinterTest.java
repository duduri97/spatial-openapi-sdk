package io.github.duduri97.spatial;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class RuntimePolicyAndFingerprinterTest {

    @Autowired
    private MockMvc mockMvc;

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void runtimePolicyHotSwapEnforcesBoundsReasonAndNonDeletion() throws Exception {
        // Missing change reason on ENFORCED policy -> 400
        mockMvc.perform(put("/api/v1/ops/policies/AUTH_MAX_LOGIN_FAILURES")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"value\":6,\"reason\":\"\"}"))
                .andExpect(status().isBadRequest());

        // Out-of-bounds value -> 400
        mockMvc.perform(put("/api/v1/ops/policies/AUTH_MAX_LOGIN_FAILURES")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"value\":99,\"reason\":\"invalid test\"}"))
                .andExpect(status().isBadRequest());

        // Valid hot-swap succeeds immediately
        MvcResult ok = mockMvc.perform(put("/api/v1/ops/policies/AUTH_MAX_LOGIN_FAILURES")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"value\":6,\"reason\":\"security audit recommendation\"}"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(mapper.readTree(ok.getResponse().getContentAsString()).get("currentValue").asInt()).isEqualTo(6);

        // ENFORCED policy cannot be deleted -> 403
        mockMvc.perform(delete("/api/v1/ops/policies/AUTH_MAX_LOGIN_FAILURES"))
                .andExpect(status().isForbidden());

        // Snapshot returns separated enforced/advisory groups
        MvcResult snap = mockMvc.perform(get("/api/v1/ops/policies")).andExpect(status().isOk()).andReturn();
        JsonNode snapJson = mapper.readTree(snap.getResponse().getContentAsString());
        assertThat(snapJson.get("enforced").size()).isGreaterThanOrEqualTo(3);
    }

    @Test
    void errorFingerprinterRedactsPiiAndGroupsMatchingStackTraces() throws Exception {
        String err1 = "TimeoutException: HikariPool-1 failed for user alice@example.com from 10.20.30.40 bearer eyJhbGciOi req=987654";
        String err2 = "TimeoutException: HikariPool-1 failed for user bob@example.org from 192.168.1.99 bearer secretToken99 req=123456";

        MvcResult r1 = mockMvc.perform(post("/api/v1/ops/errors/fingerprint")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"stackTrace\":\"" + err1 + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        MvcResult r2 = mockMvc.perform(post("/api/v1/ops/errors/fingerprint")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"stackTrace\":\"" + err2 + "\"}"))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode g1 = mapper.readTree(r1.getResponse().getContentAsString());
        JsonNode g2 = mapper.readTree(r2.getResponse().getContentAsString());
        assertThat(g1.get("fingerprint").asString()).isEqualTo(g2.get("fingerprint").asString());
        assertThat(g2.get("occurrences").asLong()).isGreaterThanOrEqualTo(2);
        String sig = g2.get("sanitizedSignature").asString();
        assertThat(sig).contains("[EMAIL_REDACTED]").contains("[IP_REDACTED]").contains("[SECRET_REDACTED]")
                .doesNotContain("alice@example.com").doesNotContain("secretToken99");
    }
}
