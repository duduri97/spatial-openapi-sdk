package io.github.duduri97.spatial.gis;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Operational endpoints for WMS tile cache telemetry and event-driven layer invalidation from spatial-data-qa.
 */
@RestController
@RequestMapping("/api/v1")
public class LayerCacheWebhookController {

    private static final Pattern SAFE_LAYER = Pattern.compile("^[a-z0-9]+(?:-[a-z0-9]+)*$");

    public record InvalidateLayerRequest(String layer, Long revision, String versionId) {}

    private final WmsTileCacheService tileCacheService;
    private final String expectedWebhookToken;

    public LayerCacheWebhookController(
            WmsTileCacheService tileCacheService,
            @Value("${spatial.webhook.token:}") String expectedWebhookToken) {
        this.tileCacheService = tileCacheService;
        this.expectedWebhookToken = expectedWebhookToken == null ? "" : expectedWebhookToken.trim();
    }

    @PostMapping("/layers/{layer}/invalidate")
    public Map<String, Object> invalidateLayer(
            @PathVariable String layer,
            @RequestHeader(name = "X-Webhook-Token", required = false) String presentedToken,
            @RequestBody(required = false) InvalidateLayerRequest body) {
        if (!expectedWebhookToken.isEmpty()) {
            byte[] expected = expectedWebhookToken.getBytes(StandardCharsets.UTF_8);
            byte[] actual = (presentedToken == null ? "" : presentedToken).getBytes(StandardCharsets.UTF_8);
            if (!MessageDigest.isEqual(expected, actual)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Invalid webhook token");
            }
        }
        if (layer == null || layer.length() > 64 || !SAFE_LAYER.matcher(layer).matches()) {
            throw new IllegalArgumentException("Invalid layer identifier");
        }
        long newEpoch = tileCacheService.invalidateLayer(layer);
        return Map.of(
                "layer", layer,
                "invalidated", true,
                "scopedInvalidation", true,
                "revisionEpoch", newEpoch,
                "reportedRevision", body == null || body.revision() == null ? 0L : Math.max(0L, body.revision())
        );
    }

    @GetMapping("/wms/cache-stats")
    public WmsTileCacheService.CacheStats cacheStats() {
        return tileCacheService.getStats();
    }
}
