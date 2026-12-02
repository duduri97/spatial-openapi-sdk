package io.github.duduri97.spatial.monitor;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class ActivityMonitorIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ActivityMonitorService monitorService;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void sanitizesCorrelationIdDeduplicatesBeaconsAndMasksPiiInClusters() throws Exception {
        // 1. Valid X-Request-Id is echoed back
        mockMvc.perform(get("/api/v1/health")
                        .header("X-Request-Id", "trace-valid-2026:01"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "trace-valid-2026:01"));

        // 2. Malicious / malformed X-Request-Id (CRLF / spaces) is rejected & replaced with fresh req-*
        String minted = mockMvc.perform(get("/api/v1/health")
                        .header("X-Request-Id", "bad id\r\nInjected: true"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getHeader("X-Request-Id");
        assertThat(minted).startsWith("req-");

        // 3. Beacon ingestion + idempotency deduplication
        String beaconPayload = """
                {
                  "eventId": "evt-unique-9001",
                  "eventType": "DWELL",
                  "screenName": "2D·3D 분할 관제 화면",
                  "targetLayer": "SENSOR",
                  "durationMs": 25000,
                  "sessionUser": "analyst@company.co.kr"
                }
                """;
        mockMvc.perform(post("/api/v1/monitor/beacon")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(beaconPayload))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.accepted").value(true));

        // Retry with same eventId -> deduplicated
        mockMvc.perform(post("/api/v1/monitor/beacon")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(beaconPayload))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.accepted").value(false))
                .andExpect(jsonPath("$.deduplicated").value(true));

        // 4. Unauthorized OpenAPI call is captured in security block timeline with resolved operation name
        mockMvc.perform(get("/openapi/v1/transform")
                        .header("X-Request-Id", "sec-block-001"))
                .andExpect(status().isUnauthorized());

        // 5. Verify PII & secret masking in error clustering
        String masked = monitorService.maskSensitive(
                "Auth failure for admin@corp.kr with token spk_secret998877 at obj@1a2b3c4d line 442");
        assertThat(masked).doesNotContain("admin@corp.kr", "spk_secret998877", "1a2b3c4d");
        assertThat(masked).contains("***@***", "[REDACTED_CREDENTIAL]");

        // 6. Query dashboard with 4XX filter
        String dashJson = mockMvc.perform(get("/api/v1/monitor/dashboard")
                        .param("status", "4XX")
                        .param("keyword", "좌표계"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        JsonNode dash = objectMapper.readTree(dashJson);
        assertThat(dash.get("securityBlockCount").asLong()).isGreaterThanOrEqualTo(1L);
        assertThat(dash.get("recentEvents").get(0).get("operationName").asString()).contains("좌표계 변환");
    }
}
