package io.github.duduri97.spatial.embed;

import io.github.duduri97.spatial.security.SecurityGuardrails;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Dynamic CSP frame-ancestors 2D/3D Map Embed Gateway and Fail-Fast Layer Security Grade API.
 */
@RestController
public class EmbedGatewayController {

    private final EmbedPolicyService policyService;

    public EmbedGatewayController(EmbedPolicyService policyService) {
        this.policyService = policyService;
    }

    @GetMapping(value = "/embed/map", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> embedMap(
            @RequestParam String apiKey,
            @RequestParam(defaultValue = "spatial:spatial_features") String layer,
            @RequestParam(defaultValue = "EPSG:5186") String crs) {
        String csp = policyService.buildDynamicCspHeader(apiKey);
        policyService.assertLayerAccessible(layer, true);

        String safeLayer = htmlEscape(SecurityGuardrails.stripCrlf(layer));
        String safeCrs = htmlEscape(SecurityGuardrails.stripCrlf(crs));
        String html = """
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="utf-8" />
                  <title>Spatial Embed Map</title>
                </head>
                <body>
                  <div id="map-embed" data-layer="%s" data-crs="%s">Embedded Spatial Map Ready</div>
                  <script>
                    // Strip apiKey from address bar immediately after bootstrap
                    if (window.history && window.history.replaceState) {
                      const u = new URL(window.location.href);
                      u.searchParams.delete('apiKey');
                      window.history.replaceState({}, document.title, u.pathname + u.search + u.hash);
                    }
                  </script>
                </body>
                </html>
                """.formatted(safeLayer, safeCrs);

        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_HTML)
                .header("Content-Security-Policy", csp)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(html);
    }

    @GetMapping("/api/v1/layers/{layer}/access-check")
    public Map<String, Object> checkLayerAccess(
            @PathVariable String layer,
            @RequestParam(defaultValue = "false") boolean privileged) {
        policyService.assertLayerAccessible(layer, privileged);
        return Map.of(
                "layer", SecurityGuardrails.stripCrlf(layer),
                "grade", policyService.resolveLayerGrade(layer).name(),
                "allowed", true
        );
    }

    @PutMapping("/api/v1/layers/{layer}/security-grade")
    public Map<String, Object> updateLayerGrade(
            @PathVariable String layer,
            @RequestBody Map<String, String> body) {
        EmbedPolicyService.SecurityGrade updated = policyService.updateLayerGrade(layer, body.get("grade"));
        return Map.of(
                "layer", SecurityGuardrails.stripCrlf(layer),
                "grade", updated.name(),
                "cacheInvalidated", true
        );
    }

    private static String htmlEscape(String raw) {
        return raw.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }
}
