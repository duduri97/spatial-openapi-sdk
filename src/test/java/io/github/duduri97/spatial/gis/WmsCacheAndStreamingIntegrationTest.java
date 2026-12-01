package io.github.duduri97.spatial.gis;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class WmsCacheAndStreamingIntegrationTest {

    private static final String DEMO_KEY = "demo-spatial-key-2026";

    @Autowired
    private MockMvc mockMvc;

    @Test
    void cachesWmsTilesSupports304ConditionalRequestsEpsg5179AndWebhookInvalidation() throws Exception {
        // 1. Initial WMS GetMap in EPSG:5179 -> MISS + ETag
        MvcResult first = mockMvc.perform(get("/geoserver/spatial/wms")
                        .param("SERVICE", "WMS")
                        .param("REQUEST", "GetMap")
                        .param("CRS", "EPSG:5179")
                        .param("BBOX", "950000,1948000,958000,1956000")
                        .param("WIDTH", "256")
                        .param("HEIGHT", "256"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Tile-Cache", "MISS"))
                .andExpect(header().exists(HttpHeaders.ETAG))
                .andReturn();

        String etag1 = first.getResponse().getHeader(HttpHeaders.ETAG);
        assertThat(first.getResponse().getContentAsByteArray().length).isGreaterThan(200);

        // 2. Repeat identical request -> HIT with same ETag
        mockMvc.perform(get("/geoserver/spatial/wms")
                        .param("SERVICE", "WMS")
                        .param("REQUEST", "GetMap")
                        .param("CRS", "EPSG:5179")
                        .param("BBOX", "950000,1948000,958000,1956000")
                        .param("WIDTH", "256")
                        .param("HEIGHT", "256"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Tile-Cache", "HIT"))
                .andExpect(header().string(HttpHeaders.ETAG, etag1));

        // 3. Conditional request with If-None-Match -> 304 Not Modified (zero body)
        mockMvc.perform(get("/geoserver/spatial/wms")
                        .param("SERVICE", "WMS")
                        .param("REQUEST", "GetMap")
                        .param("CRS", "EPSG:5179")
                        .param("BBOX", "950000,1948000,958000,1956000")
                        .param("WIDTH", "256")
                        .param("HEIGHT", "256")
                        .header(HttpHeaders.IF_NONE_MATCH, etag1))
                .andExpect(status().isNotModified())
                .andExpect(header().string("X-Tile-Cache", "HIT"));

        // 4. Trigger downstream invalidation webhook from spatial-data-qa -> bumps revisionEpoch & evicts cache
        mockMvc.perform(post("/api/v1/layers/equipment-safety-zones/invalidate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"layer\":\"equipment-safety-zones\",\"revision\":5}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.invalidated").value(true));

        String etag2 = mockMvc.perform(get("/geoserver/spatial/wms")
                        .param("SERVICE", "WMS")
                        .param("REQUEST", "GetMap")
                        .param("CRS", "EPSG:5179")
                        .param("BBOX", "950000,1948000,958000,1956000")
                        .param("WIDTH", "256")
                        .param("HEIGHT", "256")
                        .header(HttpHeaders.IF_NONE_MATCH, etag1))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Tile-Cache", "MISS"))
                .andReturn().getResponse().getHeader(HttpHeaders.ETAG);
        assertThat(etag2).isNotEqualTo(etag1);

        // 5. Verify cache-stats telemetry
        mockMvc.perform(get("/api/v1/wms/cache-stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hits").isNumber())
                .andExpect(jsonPath("$.notModified304").value(1))
                .andExpect(jsonPath("$.invalidations").isNumber());
    }

    @Test
    void streamsChunkedExportAndSanitizesCwe113HeaderSplitting() throws Exception {
        MvcResult started = mockMvc.perform(get("/openapi/v1/features/export")
                        .param("format", "csv")
                        .param("layer", "LANDMARK")
                        .param("repeatMultiplier", "3")
                        .param("filename", "evil\r\nSet-Cookie: hacked=1")
                        .header("X-API-Key", DEMO_KEY))
                .andExpect(request().asyncStarted())
                .andReturn();

        MvcResult done = mockMvc.perform(asyncDispatch(started))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Estimated-Rows", "15"))
                .andReturn();

        String disposition = done.getResponse().getHeader(HttpHeaders.CONTENT_DISPOSITION);
        assertThat(disposition).isEqualTo("attachment; filename=\"evilSet-Cookiehacked1.csv\"");
        assertThat(disposition).doesNotContain("\r", "\n");

        String csv = done.getResponse().getContentAsString();
        assertThat(csv).contains("Seoul City Hall");
        assertThat(csv.trim().split("\r\n")).hasSize(16); // 1 header + 15 data rows
    }
}
