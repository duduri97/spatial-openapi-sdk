package io.github.duduri97.spatial.gis;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class SubsurfaceAndStaleFallbackIntegrationTest {

    private static final String DEMO_KEY = "demo-spatial-key-2026";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private CoordinateTransformService transformService;

    @Test
    void computesEpsg5186SubsurfaceCrossSectionAndDetectsExcavationClearanceRisk() throws Exception {
        mockMvc.perform(get("/openapi/v1/subsurface/corridors")
                        .header("X-API-Key", DEMO_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(6))
                .andExpect(jsonPath("$[0].id").value("WATER-MAIN-800"));

        String requestJson = """
                {
                  "startLon": 126.9735,
                  "startLat": 37.5695,
                  "endLon": 126.9825,
                  "endLat": 37.5635,
                  "excavationDepthMeters": 1.85
                }
                """;

        mockMvc.perform(post("/openapi/v1/subsurface/cross-section")
                        .header("X-API-Key", DEMO_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.calculationCrs").value("EPSG:5186"))
                .andExpect(jsonPath("$.lengthDistortionPercentPrevented").isNumber())
                .andExpect(jsonPath("$.totalIntersections").isNumber())
                .andExpect(jsonPath("$.warningOrCriticalCount").isNumber())
                .andExpect(jsonPath("$.hits[0].chainageMeters").isNumber())
                .andExpect(jsonPath("$.hits[0].crownDepthMeters").isNumber())
                .andExpect(jsonPath("$.hits[0].riskLevel").isString());

        // Reject zero-length / invalid section line with 400
        mockMvc.perform(post("/openapi/v1/subsurface/cross-section")
                        .header("X-API-Key", DEMO_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"startLon\":126.9780,\"startLat\":37.5665,\"endLon\":126.9780,\"endLat\":37.5665}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void servesStaleIfErrorTileDuringDownstreamDbOutageWithinGraceWindow() throws Exception {
        AtomicLong fakeClock = new AtomicLong(1_000_000L);
        WmsTileCacheService cacheService = new WmsTileCacheService(fakeClock::get);

        SpatialFeatureRepository repo = mock(SpatialFeatureRepository.class);
        when(repo.findInBoundingBox(nullable(String.class), anyDouble(), anyDouble(), anyDouble(), anyDouble()))
                .thenReturn(java.util.List.of());

        WmsImageController controller = new WmsImageController(repo, transformService, cacheService);
        Map<String, String> params = Map.of(
                "SERVICE", "WMS",
                "REQUEST", "GetMap",
                "CRS", "EPSG:5186",
                "BBOX", "197000,551000,199000,553000",
                "WIDTH", "128",
                "HEIGHT", "128"
        );

        // 1. Initial render -> MISS
        ResponseEntity<?> initial = controller.handleWms(params, null);
        assertThat(initial.getHeaders().getFirst("X-Tile-Cache")).isEqualTo("MISS");
        byte[] goodPng = (byte[]) initial.getBody();
        assertThat(goodPng).isNotEmpty();

        // 2. Advance past fresh TTL (300s) but within stale-if-error grace window (+120s = 420s total)
        fakeClock.addAndGet(WmsTileCacheService.FRESH_TTL_MILLIS + 120_000L);

        // Simulate transient DB outage during revalidation
        when(repo.findInBoundingBox(anyString(), anyDouble(), anyDouble(), anyDouble(), anyDouble()))
                .thenThrow(new RuntimeException("Simulated transient connection timeout"));
        when(repo.findInBoundingBox(nullable(String.class), anyDouble(), anyDouble(), anyDouble(), anyDouble()))
                .thenThrow(new RuntimeException("Simulated transient connection timeout"));

        ResponseEntity<?> degraded = controller.handleWms(params, null);
        assertThat(degraded.getStatusCode().value()).isEqualTo(200);
        assertThat(degraded.getHeaders().getFirst("X-Tile-Cache")).isEqualTo("STALE_IF_ERROR");
        assertThat(degraded.getHeaders().getFirst("Warning")).contains("111");
        assertThat((byte[]) degraded.getBody()).isEqualTo(goodPng);
        assertThat(cacheService.getStats().staleIfErrorFallbacks()).isEqualTo(1L);
    }
}
