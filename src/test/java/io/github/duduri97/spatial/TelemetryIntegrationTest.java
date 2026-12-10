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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class TelemetryIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void recordsCookielessPageViewsInteractionsAndActiveDwellTime() throws Exception {
        // 1. Ingest PAGE_VIEW via text/plain (navigator.sendBeacon compatibility)
        mockMvc.perform(post("/api/telemetry/events")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("{\"sessionId\":\"sess-alpha-01\",\"appId\":\"realtime-3d-twin\",\"eventType\":\"PAGE_VIEW\",\"featureKey\":\"landing\",\"pagePath\":\"/#preset=auth\",\"referrer\":\"https://github.com/duduri97?tab=repositories\",\"activeDwellSec\":0}"))
                .andExpect(status().isAccepted());

        // 2. Ingest INTERACTION + DWELL_HEARTBEAT
        mockMvc.perform(post("/api/telemetry/events")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"sess-alpha-01\",\"appId\":\"realtime-3d-twin\",\"eventType\":\"INTERACTION\",\"featureKey\":\"2d_3d_switch\",\"pagePath\":\"/\",\"referrer\":\"\",\"activeDwellSec\":45}"))
                .andExpect(status().isAccepted());

        mockMvc.perform(post("/api/telemetry/events")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sessionId\":\"sess-alpha-01\",\"appId\":\"realtime-3d-twin\",\"eventType\":\"DWELL_HEARTBEAT\",\"featureKey\":\"session\",\"pagePath\":\"/\",\"referrer\":\"\",\"activeDwellSec\":120}"))
                .andExpect(status().isAccepted());

        // 3. Summary aggregates unique sessions, dwell seconds, top features, and strips referrer query strings
        MvcResult res = mockMvc.perform(get("/api/telemetry/summary?days=7"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode json = mapper.readTree(res.getResponse().getContentAsString());
        assertThat(json.get("pageViews").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(json.get("uniqueSessions").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(json.get("avgActiveDwellSec").asDouble()).isGreaterThanOrEqualTo(120.0);
        assertThat(json.get("topFeatures").get("2d_3d_switch").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(json.get("topReferrers").get("github.com").asLong()).isGreaterThanOrEqualTo(1);

        // 4. Markdown report renders cleanly for GitHub weekly/monthly logs
        MvcResult mdRes = mockMvc.perform(get("/api/telemetry/report.md?days=7"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(mdRes.getResponse().getContentAsString())
                .contains("Telemetry Summary (Last 7 Days)")
                .contains("Avg Active Dwell");
    }
}
