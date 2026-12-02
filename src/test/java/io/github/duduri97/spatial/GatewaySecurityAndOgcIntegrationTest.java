package io.github.duduri97.spatial;

import io.github.duduri97.spatial.apikey.ApiKey;
import io.github.duduri97.spatial.apikey.ApiKeyRepository;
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
class GatewaySecurityAndOgcIntegrationTest {

    private static final String DEMO_KEY = "demo-spatial-key-2026";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApiKeyRepository apiKeyRepository;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void storesOnlySha256HashInDatabaseAndPreventsPlaintextKeyLeakage() throws Exception {
        String applyRes = mockMvc.perform(post("/api/v1/keys/apply")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"applicationName":"ZeroPlaintextClient","ownerName":"security-qa","dailyQuota":50}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.keyValue").isNotEmpty())
                .andExpect(jsonPath("$.keyPrefix").isNotEmpty())
                .andReturn().getResponse().getContentAsString();

        JsonNode issued = objectMapper.readTree(applyRes);
        long id = issued.get("id").asLong();
        String rawSecret = issued.get("keyValue").asString();
        String prefix = issued.get("keyPrefix").asString();

        // 1. Verify JPA entity in DB never stores raw secret — only 64-char hex SHA-256 hash
        ApiKey entity = apiKeyRepository.findById(id).orElseThrow();
        assertThat(entity.getKeyHash()).hasSize(64).doesNotContain(rawSecret);
        assertThat(entity.getKeyPrefix()).isEqualTo(prefix);

        // 2. Subsequent admin endpoints (approve & list) must NOT return raw keyValue or keyHash
        mockMvc.perform(post("/api/v1/keys/{id}/approve", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.maskedKey").value(prefix + "***"))
                .andExpect(jsonPath("$.keyValue").doesNotExist())
                .andExpect(jsonPath("$.keyHash").doesNotExist());

        String listRes = mockMvc.perform(get("/api/v1/keys"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(listRes).doesNotContain(rawSecret).doesNotContain(entity.getKeyHash());

        // 3. Same-prefix forged key must be rejected via constant-time digest check
        String forgedSamePrefix = prefix + "000000000000000000000000";
        mockMvc.perform(get("/openapi/v1/layers").header("X-API-Key", forgedSamePrefix))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("API_KEY_INVALID"));

        // 4. Genuine secret succeeds, and metrics summary never exposes raw secret
        mockMvc.perform(get("/openapi/v1/layers").header("X-API-Key", rawSecret))
                .andExpect(status().isOk());

        String metricsJson = mockMvc.perform(get("/api/v1/metrics/summary"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(metricsJson).doesNotContain(rawSecret);
    }

    @Test
    void servesOpenApi30SpecAndInteractiveSwaggerUi() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openapi").value("3.0.3"))
                .andExpect(jsonPath("$.components.securitySchemes.ApiKeyAuth.name").value("X-API-Key"))
                .andExpect(jsonPath("$.paths['/openapi/ogc/collections/{collectionId}/items']").exists())
                .andExpect(jsonPath("$.paths['/openapi/v1/transform/local-origin']").exists());

        String html = mockMvc.perform(get("/swagger-ui.html"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("/v3/api-docs", "SwaggerUIBundle");
    }

    @Test
    void supportsOgcApiFeaturesPart1AndPart2CrsWithContentCrsHeader() throws Exception {
        mockMvc.perform(get("/openapi/ogc").header("X-API-Key", DEMO_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.links").isArray());

        mockMvc.perform(get("/openapi/ogc/conformance").header("X-API-Key", DEMO_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conformsTo[0]").value("http://www.opengis.net/spec/ogcapi-features-1/1.0/conf/core"));

        mockMvc.perform(get("/openapi/ogc/collections").header("X-API-Key", DEMO_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.collections[0].id").value("spatial-features"));

        String items5179 = mockMvc.perform(get("/openapi/ogc/collections/spatial-features/items")
                        .param("crs", "EPSG:5179")
                        .param("limit", "5")
                        .header("X-API-Key", DEMO_KEY))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Crs", "<http://www.opengis.net/def/crs/EPSG/0/5179>"))
                .andExpect(jsonPath("$.type").value("FeatureCollection"))
                .andExpect(jsonPath("$.numberMatched").value(15))
                .andExpect(jsonPath("$.numberReturned").value(5))
                .andReturn().getResponse().getContentAsString();

        JsonNode coords = objectMapper.readTree(items5179)
                .get("features").get(0).get("geometry").get("coordinates");
        assertThat(coords.get(0).asDouble()).isGreaterThan(900_000.0);
        assertThat(coords.get(1).asDouble()).isGreaterThan(1_900_000.0);

        // Published safety-zone polygons also transform cleanly via OGC API Features Part 2
        mockMvc.perform(get("/openapi/ogc/collections/equipment-safety-zones/items")
                        .param("crs", "EPSG:5186")
                        .header("X-API-Key", DEMO_KEY))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Crs", "<http://www.opengis.net/def/crs/EPSG/0/5186>"))
                .andExpect(jsonPath("$.features[0].geometry.type").value("Polygon"));

        // Non-intersecting bbox filters out safety-zone polygons per OGC API - Features Part 1
        mockMvc.perform(get("/openapi/ogc/collections/equipment-safety-zones/items")
                        .param("bbox", "129.0,35.0,129.2,35.2")
                        .header("X-API-Key", DEMO_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.numberMatched").value(0));

        // Excessive dailyQuota (> 100,000) is rejected with 400 VALIDATION_ERROR
        mockMvc.perform(post("/api/v1/keys/apply")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"applicationName":"QuotaAbuse","ownerName":"tester","dailyQuota":9999999}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void computesRelativeToCenterLocalOriginOffsetsAndQuantifiesFloat32Jitter() throws Exception {
        String res = mockMvc.perform(get("/openapi/v1/transform/local-origin")
                        .param("lon", "126.9792")
                        .param("lat", "37.5655")
                        .param("elevation", "14.5")
                        .param("anchorLon", "126.9780")
                        .param("anchorLat", "37.5665")
                        .param("crs", "EPSG:3857")
                        .header("X-API-Key", DEMO_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.crs").value("EPSG:3857"))
                .andReturn().getResponse().getContentAsString();

        JsonNode node = objectMapper.readTree(res);
        assertThat(node.get("projectedX").asDouble()).isGreaterThan(14_000_000.0);
        assertThat(Math.abs(node.get("lx").asDouble())).isLessThan(300.0);
        assertThat(node.get("ly").asDouble()).isEqualTo(14.5);
        assertThat(node.get("directFloat32WorstStepMm").asDouble())
                .isGreaterThan(node.get("rtcFloat32WorstStepMm").asDouble() * 1000.0);
    }
}
