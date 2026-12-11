package io.github.duduri97.spatial;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class PortalHomeApiIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void suggestCategoriesAndFeaturedLayersEnforceFailClosedPublicVisibility() throws Exception {
        // 1. Autocomplete hides PRIVATE layer by default
        MvcResult suggest = mockMvc.perform(get("/api/v1/portal/suggest").param("q", "5186"))
                .andExpect(status().isOk()).andReturn();
        String suggestBody = suggest.getResponse().getContentAsString();
        assertThat(suggestBody).contains("layer-subsurface").doesNotContain("layer-classified-grid");

        // 2. Categories return grouped counts on normal path and empty list on Fail-Closed error
        MvcResult okCat = mockMvc.perform(get("/api/v1/portal/categories")).andExpect(status().isOk()).andReturn();
        JsonNode okJson = mapper.readTree(okCat.getResponse().getContentAsString());
        assertThat(okJson.get("status").asString()).isEqualTo("OK");
        assertThat(okJson.get("categories").size()).isGreaterThanOrEqualTo(3);

        MvcResult failCat = mockMvc.perform(get("/api/v1/portal/categories").param("simulateAuthError", "true"))
                .andExpect(status().isOk()).andReturn();
        JsonNode failJson = mapper.readTree(failCat.getResponse().getContentAsString());
        assertThat(failJson.get("status").asString()).isEqualTo("FAIL_CLOSED");
        assertThat(failJson.get("categories").size()).isZero();

        // 3. Featured layers expose only public catalog items
        MvcResult feat = mockMvc.perform(get("/api/v1/portal/featured-layers")).andExpect(status().isOk()).andReturn();
        assertThat(feat.getResponse().getContentAsString()).doesNotContain("PRIVATE");
    }
}
