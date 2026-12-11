package io.github.duduri97.spatial;

import io.github.duduri97.spatial.security.SecurityGuardrails;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class EmbedSdkAndSecurityGuardrailsTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void securityGuardrailsBlockSsrfXxeIdorOverflowFormulaAndSvgXss() {
        // SSRF blocks localhost, loopback, private IP, cloud metadata, non-http schemes
        assertThatThrownBy(() -> SecurityGuardrails.assertSafeExternalUrl("http://127.0.0.1:8080/admin"))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> SecurityGuardrails.assertSafeExternalUrl("http://169.254.169.254/latest/meta-data/"))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> SecurityGuardrails.assertSafeExternalUrl("file:///etc/passwd"))
                .isInstanceOf(ResponseStatusException.class);

        // XXE blocks DOCTYPE / external entities while allowing safe XML
        String xxe = "<?xml version=\"1.0\"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><root>&xxe;</root>";
        assertThatThrownBy(() -> SecurityGuardrails.parseXmlSafely(xxe))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(SecurityGuardrails.parseXmlSafely("<wfs:FeatureCollection xmlns:wfs=\"http://www.opengis.net/wfs\"/>"))
                .isNotNull();

        // IDOR & Path Traversal
        assertThatThrownBy(() -> SecurityGuardrails.assertResourceOwnership("user-a", "user-b", "report.pdf"))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> SecurityGuardrails.assertResourceOwnership("user-a", "user-a", "../secret.txt"))
                .isInstanceOf(ResponseStatusException.class);
        SecurityGuardrails.assertResourceOwnership("user-a", "user-a", "layer-v1.geojson");

        // CWE-190 integer overflow & CRLF & CSV Formula Injection
        assertThat(SecurityGuardrails.safePageOffset(3, 50, 100)).isEqualTo(150L);
        assertThatThrownBy(() -> SecurityGuardrails.safePageOffset(Integer.MAX_VALUE, 101, 100))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(SecurityGuardrails.stripCrlf("ok\r\nX-Injected: true")).isEqualTo("okX-Injected: true");
        assertThat(SecurityGuardrails.neutralizeCsvFormula("=CMD|' /C calc'!A0")).startsWith("'");
        assertThat(SecurityGuardrails.neutralizeCsvFormula("Seoul City Hall")).isEqualTo("Seoul City Hall");

        // Magic-byte upload validation blocks SVG XSS and accepts valid PNG / GeoJSON
        assertThatThrownBy(() -> SecurityGuardrails.detectSafeUploadType("avatar.png", "<svg onload=alert(1)>".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(SecurityGuardrails.detectSafeUploadType("tile.png", new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A}))
                .isEqualTo("image/png");
        assertThat(SecurityGuardrails.detectSafeUploadType("zones.geojson", "{\"type\":\"FeatureCollection\"}".getBytes(StandardCharsets.UTF_8)))
                .isEqualTo("application/geo+json");

        // HMAC IP pseudonymization is deterministic within process and hides raw IP
        String pseudo1 = SecurityGuardrails.pseudonymizeIp("203.0.113.42");
        String pseudo2 = SecurityGuardrails.pseudonymizeIp("203.0.113.42");
        assertThat(pseudo1).startsWith("ip_").isEqualTo(pseudo2).doesNotContain("203.0.113");
    }

    @Test
    void embedGatewayInjectsDynamicCspFrameAncestorsAndFailFastBlocksPrivateLayers() throws Exception {
        // 1. Valid demo key receives dynamic CSP frame-ancestors + apiKey URL stripping script
        MvcResult okEmbed = mockMvc.perform(get("/embed/map")
                        .param("apiKey", "demo-spatial-key-2026")
                        .param("layer", "spatial:spatial_features")
                        .param("crs", "EPSG:5186"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Security-Policy",
                        "frame-ancestors 'self' https://duduri97.github.io http://localhost:5173"))
                .andReturn();
        assertThat(okEmbed.getResponse().getContentAsString())
                .contains("history.replaceState")
                .contains("EPSG:5186");

        // 2. Unregistered key is blocked with 403
        mockMvc.perform(get("/embed/map").param("apiKey", "unregistered-key"))
                .andExpect(status().isForbidden());

        // 3. Fail-Fast layer security grade blocks PRIVATE layer & supports immediate cache invalidation
        mockMvc.perform(get("/api/v1/layers/spatial:classified_vault/access-check").param("privileged", "true"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/layers/spatial:subsurface_corridors/access-check").param("privileged", "false"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/layers/spatial:subsurface_corridors/access-check").param("privileged", "true"))
                .andExpect(status().isOk());

        // Toggle grade to PRIVATE and verify immediate cache invalidation blocks privileged caller
        mockMvc.perform(put("/api/v1/layers/spatial:temp_layer/security-grade")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"grade\":\"PRIVATE\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/layers/spatial:temp_layer/access-check").param("privileged", "true"))
                .andExpect(status().isForbidden());
    }

    @Test
    void sdkPackagingBuildsAirGappedCustomizedZipBundle() throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/sdk/download.zip")
                        .param("origin", "https://duduri97.github.io")
                        .param("crs", "EPSG:5179")
                        .param("apiKey", "demo-spatial-key-2026"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/zip"))
                .andReturn();

        byte[] zipBytes = res.getResponse().getContentAsByteArray();
        Map<String, String> entries = new HashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entries.put(entry.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        assertThat(entries.keySet()).containsExactlyInAnyOrder("spatial-sdk.js", "index.html", "README.txt");
        assertThat(entries.get("spatial-sdk.js"))
                .contains("https://duduri97.github.io")
                .contains("EPSG:5179")
                .contains("demo-spatial-key-2026");
        assertThat(entries.get("index.html")).contains("EPSG:5179");
    }
}
