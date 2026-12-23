package io.github.duduri97.spatial;

import io.github.duduri97.spatial.monitor.RealtimeEventStreamService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class MvtSseAndPrometheusIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private RealtimeEventStreamService streamService;

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void mvtVectorTileAndBandwidthComparisonProveMajorPayloadReductionOverWmsPng() throws Exception {
        // Seoul City Hall tile at z=14: x=13970, y=6344
        MvcResult tileRes = mockMvc.perform(get("/tiles/v1/14/13970/6344.mvt"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Tile-Format", "MVT-2.1"))
                .andExpect(header().doesNotExist("Server-Timing"))
                .andReturn();

        byte[] pbf = tileRes.getResponse().getContentAsByteArray();
        assertThat(tileRes.getResponse().getContentType()).contains("application/vnd.mapbox-vector-tile");
        assertThat(pbf.length).isGreaterThan(32);
        // First protobuf tag of Tile.layers (field 3, wire type 2) = (3 << 3) | 2 = 0x1A
        assertThat(pbf[0]).isEqualTo((byte) 0x1A);

        MvcResult cmpRes = mockMvc.perform(get("/api/v1/tiles/compare-bandwidth")
                        .param("z", "14").param("x", "13970").param("y", "6344"))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode body = mapper.readTree(cmpRes.getResponse().getContentAsString());
        int wmsBytes = body.get("wmsPngBytes").asInt();
        int mvtBytes = body.get("mvtPbfBytes").asInt();
        double savings = body.get("bandwidthSavingsPercent").asDouble();

        assertThat(wmsBytes).isGreaterThan(mvtBytes);
        assertThat(savings).isGreaterThan(70.0);
        assertThat(body.get("featureCount").asInt()).isGreaterThan(0);
    }

    @Test
    void sseRingBufferReplaysExactMissedEventsByLastEventId() throws Exception {
        long baselineId = streamService.getStatus().latestEventId();

        mockMvc.perform(post("/api/v1/stream/publish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventType\":\"CACHE_INVALIDATE\",\"severity\":\"INFO\",\"source\":\"test\",\"message\":\"evt-1\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/stream/publish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventType\":\"SECURITY_ALERT\",\"severity\":\"WARN\",\"source\":\"test\",\"message\":\"evt-2\"}"))
                .andExpect(status().isOk());

        List<RealtimeEventStreamService.StreamEvent> replayed = streamService.replaySince(baselineId);
        assertThat(replayed).hasSizeGreaterThanOrEqualTo(2);
        assertThat(replayed.get(replayed.size() - 2).message()).isEqualTo("evt-1");
        assertThat(replayed.get(replayed.size() - 1).message()).isEqualTo("evt-2");

        MvcResult replayRes = mockMvc.perform(get("/api/v1/stream/replay").param("lastEventId", String.valueOf(baselineId)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode arr = mapper.readTree(replayRes.getResponse().getContentAsString());
        assertThat(arr.size()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void prometheusActuatorExportsCustomSpatialObservabilityMetrics() throws Exception {
        // Trigger at least 1 MVT tile so gauge is non-zero
        mockMvc.perform(get("/tiles/v1/14/13970/6344.mvt")).andExpect(status().isOk());

        MvcResult promRes = mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andReturn();

        String metricsText = promRes.getResponse().getContentAsString();
        assertThat(metricsText).contains("spatial_wms_singleflight_coalesced");
        assertThat(metricsText).contains("spatial_mvt_tiles_served");
        assertThat(metricsText).contains("spatial_sse_active_subscribers");
    }
}
