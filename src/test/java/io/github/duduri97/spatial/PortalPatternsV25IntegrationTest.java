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
class PortalPatternsV25IntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void gatewayFilterBlocksExternalInternalRoutesAndDuplicateCallerHeaders() throws Exception {
        // Direct external call to /internal/** -> 403
        mockMvc.perform(get("/api/v1/internal/ping"))
                .andExpect(status().isForbidden());

        // Missing internal mesh header -> 403
        mockMvc.perform(get("/api/v1/internal/ping")
                        .header("X-Caller-Service", "PORTAL"))
                .andExpect(status().isForbidden());

        // Duplicate X-Caller-Service headers -> 403
        mockMvc.perform(get("/api/v1/internal/ping")
                        .header("X-Internal-Mesh", "true")
                        .header("X-Caller-Service", "PORTAL")
                        .header("X-Caller-Service", "MAP_WORKSPACE"))
                .andExpect(status().isForbidden());

        // Valid single allowlisted internal caller -> 200
        mockMvc.perform(get("/api/v1/internal/ping")
                        .header("X-Internal-Mesh", "true")
                        .header("X-Caller-Service", "PORTAL"))
                .andExpect(status().isOk());
    }

    @Test
    void spatialAnalysisEngineExecutesAllSixOpsAndTracksOwnerLedger() throws Exception {
        for (String op : new String[]{"BUFFER", "DISTANCE", "AREA_LENGTH", "INTERSECT_CHECK", "BBOX_CLIP", "CENTROID"}) {
            MvcResult res = mockMvc.perform(post("/api/v1/analysis/execute")
                            .header("X-Actor-Id", "analyst-01")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"type\":\"" + op + "\",\"lon1\":126.978,\"lat1\":37.5665,\"lon2\":126.982,\"lat2\":37.569,\"radiusMeters\":300}"))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode j = mapper.readTree(res.getResponse().getContentAsString());
            assertThat(j.get("status").asString()).isEqualTo("SUCCEEDED");
            assertThat(j.get("type").asString()).isEqualTo(op);
        }

        // Catalog returns cached summary
        MvcResult cat = mockMvc.perform(get("/api/v1/analysis/catalog")).andExpect(status().isOk()).andReturn();
        assertThat(mapper.readTree(cat.getResponse().getContentAsString()).get("operations").size()).isEqualTo(6);

        // History returns owner's jobs
        MvcResult hist = mockMvc.perform(get("/api/v1/analysis/history").header("X-Actor-Id", "analyst-01"))
                .andExpect(status().isOk()).andReturn();
        assertThat(mapper.readTree(hist.getResponse().getContentAsString()).size()).isGreaterThanOrEqualTo(6);
    }

    @Test
    void twoPhaseFilesAsyncExportIsolationConfirmAppliedAndAllowlistedPlaygroundWork() throws Exception {
        // 1. Two-phase file stage -> hidden until commit, IDOR blocked for other actor
        MvcResult staged = mockMvc.perform(post("/api/v1/files/stage")
                        .header("X-Actor-Id", "user-a")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileName\":\"zones.geojson\",\"content\":\"{\\\"type\\\":\\\"FeatureCollection\\\"}\"}"))
                .andExpect(status().isOk()).andReturn();
        String groupId = mapper.readTree(staged.getResponse().getContentAsString()).get("fileGroupId").asString();

        mockMvc.perform(post("/api/v1/files/" + groupId + "/commit").header("X-Actor-Id", "user-b"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/files/" + groupId + "/commit").header("X-Actor-Id", "user-a"))
                .andExpect(status().isOk());

        MvcResult committed = mockMvc.perform(get("/api/v1/files/committed").header("X-Actor-Id", "user-a"))
                .andExpect(status().isOk()).andReturn();
        assertThat(committed.getResponse().getContentAsString()).contains(groupId);

        // 2. Async export job returns 202 and isolates status polling (non-owner -> 404)
        MvcResult exp = mockMvc.perform(post("/api/v1/exports/jobs")
                        .header("X-Actor-Id", "user-a")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"format\":\"CSV\",\"rowCount\":5000}"))
                .andExpect(status().isAccepted()).andReturn();
        String jobId = mapper.readTree(exp.getResponse().getContentAsString()).get("jobId").asString();

        mockMvc.perform(get("/api/v1/exports/jobs/" + jobId).header("X-Actor-Id", "user-b"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/exports/jobs/" + jobId).header("X-Actor-Id", "user-a"))
                .andExpect(status().isOk());

        // 3. Upstream timeout confirmApplied prevents duplicate submission
        MvcResult rec = mockMvc.perform(post("/api/v1/resilience/confirm-applied")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestId\":\"req-999\",\"payloadDigest\":\"sha256-abc\",\"simulateTimeoutAfterCommit\":true}"))
                .andExpect(status().isOk()).andReturn();
        assertThat(mapper.readTree(rec.getResponse().getContentAsString()).get("duplicatePrevented").asBoolean()).isTrue();

        // 4. Allowlisted OpenAPI Playground allows fixed keys and blocks arbitrary URLs (SSRF)
        mockMvc.perform(post("/api/v1/playground/execute")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"endpointKey\":\"MVT_COMPARE\",\"crs\":\"EPSG:5186\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/playground/execute")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"endpointKey\":\"http://169.254.169.254/latest/meta-data/\",\"crs\":\"EPSG:5186\"}"))
                .andExpect(status().isForbidden());
    }
}
