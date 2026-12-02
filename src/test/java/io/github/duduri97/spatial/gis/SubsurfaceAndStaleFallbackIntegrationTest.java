package io.github.duduri97.spatial.gis;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
    void computesEpsg5186CrossSectionAndDetectsParallelTrenchCorridorIntrusionWhenDenomIsZero() throws Exception {
        mockMvc.perform(get("/openapi/v1/subsurface/corridors")
                        .header("X-API-Key", DEMO_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(6));

        // 1. Diagonal cut crossing multiple corridors
        String diagonalJson = """
                {
                  "startLon": 126.9735,
                  "startLat": 37.5695,
                  "endLon": 126.9825,
                  "endLat": 37.5635,
                  "excavationDepthMeters": 1.85,
                  "trenchHalfWidthMeters": 1.20
                }
                """;
        mockMvc.perform(post("/openapi/v1/subsurface/cross-section")
                        .header("X-API-Key", DEMO_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(diagonalJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.calculationCrs").value("EPSG:5186"))
                .andExpect(jsonPath("$.totalIntersections").isNumber())
                .andExpect(jsonPath("$.warningOrCriticalCount").isNumber());

        // 2. Parallel trench running East-West ~0.55m north of TELECOM-OPT-300 (lat=37.5669 -> 0 centerline crossings!)
        String parallelTrenchJson = """
                {
                  "startLon": 126.9720,
                  "startLat": 37.566905,
                  "endLon": 126.9830,
                  "endLat": 37.566905,
                  "excavationDepthMeters": 1.40,
                  "trenchHalfWidthMeters": 1.00
                }
                """;
        mockMvc.perform(post("/openapi/v1/subsurface/cross-section")
                        .header("X-API-Key", DEMO_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(parallelTrenchJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.parallelCorridorHazards[0].corridorId").value("TELECOM-OPT-300"))
                .andExpect(jsonPath("$.parallelCorridorHazards[0].riskLevel").value("CRITICAL_PARALLEL_INTRUSION"));

        // 3. Reject zero-length section line
        mockMvc.perform(post("/openapi/v1/subsurface/cross-section")
                        .header("X-API-Key", DEMO_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"startLon\":126.9780,\"startLat\":37.5665,\"endLon\":126.9780,\"endLat\":37.5665}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void coalescesConcurrentWmsCacheMissStampedeViaSingleflightAndPreservesUnrelatedLayerCaches() throws Exception {
        AtomicLong fakeClock = new AtomicLong(1_000_000L);
        WmsTileCacheService cacheService = new WmsTileCacheService(fakeClock::get);
        AtomicInteger dbQueryCount = new AtomicInteger();

        SpatialFeatureRepository repo = mock(SpatialFeatureRepository.class);
        when(repo.findInBoundingBox(nullable(String.class), anyDouble(), anyDouble(), anyDouble(), anyDouble()))
                .thenAnswer(inv -> {
                    dbQueryCount.incrementAndGet();
                    Thread.sleep(35L); // Hold leader render briefly so all 24 callers overlap on the same key
                    return List.of();
                });

        WmsImageController controller = new WmsImageController(repo, transformService, cacheService);
        Map<String, String> compositeParams = Map.of(
                "SERVICE", "WMS", "REQUEST", "GetMap", "CRS", "EPSG:5186",
                "LAYERS", "spatial:spatial_features",
                "BBOX", "197000,551000,199000,553000", "WIDTH", "128", "HEIGHT", "128"
        );

        // 1. 24 concurrent callers hit the same uncached tile -> only 1 DB/render execution, 23 COALESCED_HIT!
        int threads = 24;
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<ResponseEntity<?>>> tasks = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    return controller.handleWms(compositeParams, null);
                });
            }
            List<Future<ResponseEntity<?>>> futures = new ArrayList<>();
            for (var t : tasks) futures.add(pool.submit(t));
            startGate.countDown();

            int leaderMisses = 0;
            int coalescedHits = 0;
            for (var f : futures) {
                ResponseEntity<?> resp = f.get(10, TimeUnit.SECONDS);
                String hdr = resp.getHeaders().getFirst("X-Tile-Cache");
                if ("MISS".equals(hdr)) leaderMisses++;
                else if ("COALESCED_HIT".equals(hdr)) coalescedHits++;
            }
            assertThat(dbQueryCount.get()).isEqualTo(1);
            assertThat(leaderMisses).isEqualTo(1);
            assertThat(coalescedHits).isEqualTo(23);
        } finally {
            pool.shutdownNow();
        }

        // 2. Scoped layer invalidation preserves unrelated single-layer cache (PARK) while invalidating composite ALL
        Map<String, String> parkParams = Map.of(
                "SERVICE", "WMS", "REQUEST", "GetMap", "CRS", "EPSG:5186",
                "LAYERS", "spatial:PARK",
                "BBOX", "197000,551000,199000,553000", "WIDTH", "128", "HEIGHT", "128"
        );
        assertThat(controller.handleWms(parkParams, null).getHeaders().getFirst("X-Tile-Cache")).isEqualTo("MISS");
        cacheService.invalidateLayer("equipment-safety-zones");

        assertThat(controller.handleWms(parkParams, null).getHeaders().getFirst("X-Tile-Cache")).isEqualTo("HIT");
        assertThat(controller.handleWms(compositeParams, null).getHeaders().getFirst("X-Tile-Cache")).isEqualTo("MISS");

        // 3. Stale-if-error fallback when fresh TTL expires and downstream DB throws
        fakeClock.addAndGet(WmsTileCacheService.FRESH_TTL_MILLIS + 120_000L);
        when(repo.findInBoundingBox(anyString(), anyDouble(), anyDouble(), anyDouble(), anyDouble()))
                .thenThrow(new RuntimeException("Simulated transient connection timeout"));
        when(repo.findInBoundingBox(nullable(String.class), anyDouble(), anyDouble(), anyDouble(), anyDouble()))
                .thenThrow(new RuntimeException("Simulated transient connection timeout"));

        ResponseEntity<?> degraded = controller.handleWms(compositeParams, null);
        assertThat(degraded.getStatusCode().value()).isEqualTo(200);
        assertThat(degraded.getHeaders().getFirst("X-Tile-Cache")).isEqualTo("STALE_IF_ERROR");
        assertThat(cacheService.getStats().staleIfErrorFallbacks()).isEqualTo(1L);
    }
}
