package io.github.duduri97.spatial.common;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Native OpenAPI 3.0.3 JSON specification (/v3/api-docs) and interactive Swagger UI (/swagger-ui.html),
 * including complete POST requestBody JSON schemas and examples for interactive Try-it-out testing.
 */
@RestController
public class OpenApiDocController {

    @GetMapping(value = "/v3/api-docs", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> apiDocs() {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("openapi", "3.0.3");
        doc.put("info", Map.of(
                "title", "Spatial OpenAPI & OGC Features Gateway",
                "version", "2.0.0",
                "description", "Enterprise Spatial OpenAPI Gateway with SHA-256 Constant-Time Key Auth, Token Bucket, OGC API - Features (Part 1 & 2 CRS), EPSG:5186 Subsurface Cross-Section & Parallel Trench Buffer API, Singleflight + Stale-if-Error OGC WMS Cache, and Chunked Streaming Export."
        ));
        doc.put("servers", List.of(Map.of("url", "/", "description", "Current Gateway Instance")));
        doc.put("components", Map.of(
                "securitySchemes", Map.of(
                        "ApiKeyAuth", Map.of(
                                "type", "apiKey",
                                "in", "header",
                                "name", "X-API-Key",
                                "description", "Approved API key (demo default: demo-spatial-key-2026)"
                        )
                )
        ));

        List<Map<String, List<String>>> secured = List.of(Map.of("ApiKeyAuth", List.of()));
        Map<String, Object> paths = new LinkedHashMap<>();

        paths.put("/openapi/v1/transform", Map.of("get", operation(
                "Spatial OpenAPI", "Transform 2D coordinates across EPSG:4326, 3857, 5179, and 5186", secured,
                List.of(
                        queryParam("x", "number", true, "126.9780"),
                        queryParam("y", "number", true, "37.5665"),
                        queryParam("from", "string", false, "EPSG:4326"),
                        queryParam("to", "string", false, "EPSG:5179")
                ), null)));

        paths.put("/openapi/v1/transform/local-origin", Map.of("get", operation(
                "Spatial OpenAPI", "Convert WGS84 to 3D Relative-to-Center (lx, ly, lz) meter offsets & float32 jitter metrics", secured,
                List.of(
                        queryParam("lon", "number", true, "126.9792"),
                        queryParam("lat", "number", true, "37.5655"),
                        queryParam("elevation", "number", false, "14.5"),
                        queryParam("anchorLon", "number", false, "126.9780"),
                        queryParam("anchorLat", "number", false, "37.5665"),
                        queryParam("crs", "string", false, "EPSG:5179")
                ), null)));

        paths.put("/openapi/v1/features/geojson", Map.of("get", operation(
                "Spatial OpenAPI", "Query spatial features as GeoJSON within bounding box", secured,
                List.of(
                        queryParam("layer", "string", false, "LANDMARK"),
                        queryParam("limit", "integer", false, "1000")
                ), null)));

        paths.put("/openapi/v1/features/nearby", Map.of("get", operation(
                "Spatial OpenAPI", "Features within a radius, nearest first", secured,
                List.of(
                        queryParam("lon", "number", true, "126.9780"),
                        queryParam("lat", "number", true, "37.5665"),
                        queryParam("radiusMeters", "number", false, "2500"),
                        queryParam("limit", "integer", false, "100")
                ), null)));

        Map<String, Object> zone = Map.of("type", "Polygon", "coordinates", List.of(List.of(
                List.of(126.9745, 37.5665), List.of(126.9785, 37.5665), List.of(126.9785, 37.5692),
                List.of(126.9745, 37.5692), List.of(126.9745, 37.5665))));
        Map<String, Object> place = Map.of("type", "Point", "coordinates", List.of(126.9800, 37.5700));
        paths.put("/openapi/v1/analysis/measure", Map.of("post", operation(
                "Shape analysis", "Area, length, centroid and a point inside a GeoJSON shape", secured, List.of(),
                jsonBodyExample(Map.of("geometry", zone)))));
        paths.put("/openapi/v1/analysis/buffer", Map.of("post", operation(
                "Shape analysis", "The shape and everything up to distanceMeters around it", secured, List.of(),
                jsonBodyExample(Map.of("geometry", zone, "distanceMeters", 100)))));
        paths.put("/openapi/v1/analysis/overlay", Map.of("post", operation(
                "Shape analysis", "What two shapes have in common, or how far they are apart", secured, List.of(),
                jsonBodyExample(Map.of("a", zone, "b", place)))));
        paths.put("/openapi/v1/analysis/features-within", Map.of("post", operation(
                "Shape analysis", "Count and list the features inside a polygon, edges included", secured, List.of(),
                jsonBodyExample(Map.of("geometry", zone, "layer", "ALL", "limit", 100)))));

        paths.put("/openapi/ogc/collections", Map.of("get", operation(
                "OGC API - Features", "List OGC feature collections & supported CRS URIs", secured, List.of(), null)));

        paths.put("/openapi/ogc/collections/{collectionId}/items", Map.of("get", operation(
                "OGC API - Features", "Fetch OGC collection items with Part 2 CRS transformation and Content-Crs header", secured,
                List.of(
                        pathParam("collectionId", "spatial-features"),
                        queryParam("crs", "string", false, "EPSG:5179"),
                        queryParam("bbox", "string", false, "126.90,37.49,127.05,37.60"),
                        queryParam("limit", "integer", false, "50"),
                        queryParam("offset", "integer", false, "0"),
                        queryParam("after", "integer", false, "")
                ), null)));

        paths.put("/openapi/v1/features/export", Map.of("get", operation(
                "Spatial OpenAPI", "Streaming export (NDJSON / UTF-8 BOM CSV), read in chunks of 2,000 rows, at most 2,000,000 rows", secured,
                List.of(
                        queryParam("format", "string", false, "ndjson"),
                        queryParam("layer", "string", false, "ALL"),
                        queryParam("filename", "string", false, "spatial-export")
                ), null)));

        paths.put("/openapi/v1/subsurface/corridors", Map.of("get", operation(
                "Subsurface 3D GIS", "List synthetic underground utility corridors (water, HV power, telecom, district heating)", secured, List.of(), null)));

        paths.put("/openapi/v1/subsurface/cross-section", Map.of("post", operation(
                "Subsurface 3D GIS", "Compute EPSG:5186 planar cross-section profile, parallel trench corridor proximity, and clearance alerts", secured, List.of(),
                jsonBodyExample(Map.of(
                        "startLon", 126.9735,
                        "startLat", 37.5695,
                        "endLon", 126.9825,
                        "endLat", 37.5635,
                        "excavationDepthMeters", 1.85,
                        "trenchHalfWidthMeters", 1.20
                )))));

        paths.put("/api/v1/layers/{layer}/invalidate", Map.of("post", operation(
                "OGC WMS", "Scoped layer epoch invalidation webhook triggered by spatial-data-qa", List.of(),
                List.of(pathParam("layer", "equipment-safety-zones")),
                jsonBodyExample(Map.of("layer", "equipment-safety-zones", "revision", 2)))));

        paths.put("/api/v1/wms/cache-stats", Map.of("get", operation(
                "OGC WMS", "Inspect Singleflight coalesced hits, LRU hit ratio, 304 count, and stale-if-error fallbacks", List.of(), List.of(), null)));

        paths.put("/geoserver/spatial/wms", Map.of("get", operation(
                "OGC WMS", "Built-in OGC WMS 1.1.1 / 1.3.0 GetCapabilities, GetMap (Singleflight PNG), and GetFeatureInfo", List.of(),
                List.of(
                        queryParam("SERVICE", "string", true, "WMS"),
                        queryParam("REQUEST", "string", true, "GetCapabilities")
                ), null)));

        paths.put("/api/v1/keys/apply", Map.of("post", operation(
                "API Key Admin", "Issue a new SHA-256 hashed API key (plaintext returned once)", List.of(), List.of(),
                jsonBodyExample(Map.of("applicationName", "TwinViewer", "ownerName", "gis-dev", "dailyQuota", 5000)))));

        paths.put("/api/v1/keys", Map.of("get", operation(
                "API Key Admin", "List masked API key summaries (zero plaintext or hash exposure)", List.of(), List.of(), null)));

        paths.put("/api/v1/metrics/summary", Map.of("get", operation(
                "Telemetry & Security", "Query lock-free daily rollup usage metrics", List.of(), List.of(), null)));

        paths.put("/api/v1/monitor/dashboard", Map.of("get", operation(
                "Telemetry & Security", "Query correlated user & OpenAPI security forensic dashboard", List.of(), List.of(), null)));

        paths.put("/tiles/v1/{z}/{x}/{y}.mvt", Map.of("get", operation(
                "Vector Tiles (MVT 2.1)", "Fetch Mapbox Vector Tile (.pbf) containing spatial features & subsurface corridors",
                List.of(), List.of(), null)));

        paths.put("/api/v1/tiles/compare-bandwidth", Map.of("get", operation(
                "Vector Tiles (MVT 2.1)", "Benchmark live 512x512 WMS PNG bytes vs MVT .pbf vector tile bytes",
                List.of(), List.of(
                        queryParam("z", "integer", false, "14"),
                        queryParam("x", "integer", false, "13970"),
                        queryParam("y", "integer", false, "6344")
                ), null)));

        paths.put("/api/v1/stream/events", Map.of("get", operation(
                "Realtime SSE", "Subscribe to zero-polling SSE stream with Last-Event-ID ring-buffer replay",
                List.of(), List.of(queryParam("lastEventId", "integer", false, "0")), null)));

        paths.put("/actuator/prometheus", Map.of("get", operation(
                "Observability", "Scrape Micrometer Prometheus metrics (WMS Singleflight, MVT, SSE)",
                List.of(), List.of(), null)));

        paths.put("/api/v1/reconcile/run", Map.of("post", operation(
                "Reconciliation Scheduler", "Execute two-stage master-data reconciliation (Dry-Run default + Circuit Breakers)",
                List.of(), List.of(
                        queryParam("dryRun", "boolean", false, "true"),
                        queryParam("scenario", "string", false, "NORMAL")
                ), null)));

        paths.put("/api/v1/reconcile/runs", Map.of("get", operation(
                "Reconciliation Scheduler", "List bounded reconciliation audit execution runs and masked diffs",
                List.of(), List.of(), null)));

        doc.put("paths", paths);
        return doc;
    }

    @GetMapping(value = "/swagger-ui.html", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> swaggerUi() {
        String html = """
                <!DOCTYPE html>
                <html lang="ko">
                <head>
                  <meta charset="UTF-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
                  <title>Spatial OpenAPI Gateway — Swagger UI (v1.7.0)</title>
                  <link rel="stylesheet" href="https://unpkg.com/swagger-ui-dist@5.18.2/swagger-ui.css" crossorigin="anonymous" referrerpolicy="no-referrer" />
                  <style>
                    body { margin: 0; background: #f8fafc; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; }
                    .top-banner { background: #0f172a; color: #f8fafc; padding: 12px 20px; display: flex; justify-content: space-between; align-items: center; }
                    .top-banner code { background: #1e293b; color: #38bdf8; padding: 3px 7px; border-radius: 4px; }
                    .top-banner a { color: #34d399; text-decoration: none; font-size: 0.9rem; }
                  </style>
                </head>
                <body>
                  <div class="top-banner">
                    <div><strong>Spatial OpenAPI &amp; OGC Features Gateway v1.7.0</strong> · Demo Key: <code>demo-spatial-key-2026</code></div>
                    <a href="/v3/api-docs" target="_blank" rel="noreferrer">Raw OpenAPI 3.0 JSON (/v3/api-docs)</a>
                  </div>
                  <div id="swagger-ui"></div>
                  <script src="https://unpkg.com/swagger-ui-dist@5.18.2/swagger-ui-bundle.js" crossorigin="anonymous" referrerpolicy="no-referrer"></script>
                  <script>
                    window.addEventListener('load', function () {
                      if (window.SwaggerUIBundle) {
                        window.SwaggerUIBundle({
                          url: '/v3/api-docs',
                          dom_id: '#swagger-ui',
                          deepLinking: true,
                          persistAuthorization: false
                        });
                      } else {
                        fetch('/v3/api-docs').then(r => r.json()).then(spec => {
                          document.getElementById('swagger-ui').innerHTML =
                            '<pre style="padding:20px">' + JSON.stringify(spec, null, 2) + '</pre>';
                        });
                      }
                    });
                  </script>
                </body>
                </html>
                """;
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(html);
    }

    private Map<String, Object> operation(
            String tag,
            String summary,
            List<Map<String, List<String>>> security,
            List<Map<String, Object>> parameters,
            Map<String, Object> requestBody) {
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("tags", List.of(tag));
        op.put("summary", summary);
        if (!security.isEmpty()) {
            op.put("security", security);
        }
        if (!parameters.isEmpty()) {
            op.put("parameters", parameters);
        }
        if (requestBody != null) {
            op.put("requestBody", requestBody);
        }
        op.put("responses", Map.of(
                "200", Map.of("description", "Successful response"),
                "401", Map.of("description", "Missing or invalid API key"),
                "429", Map.of("description", "Token bucket or daily quota exceeded")
        ));
        return op;
    }

    private Map<String, Object> jsonBodyExample(Map<String, Object> example) {
        return Map.of(
                "required", true,
                "content", Map.of(
                        MediaType.APPLICATION_JSON_VALUE, Map.of(
                                "schema", Map.of("type", "object"),
                                "example", example
                        )
                )
        );
    }

    private Map<String, Object> queryParam(String name, String type, boolean required, String example) {
        return Map.of(
                "name", name,
                "in", "query",
                "required", required,
                "schema", Map.of("type", type, "example", example)
        );
    }

    private Map<String, Object> pathParam(String name, String example) {
        return Map.of(
                "name", name,
                "in", "path",
                "required", true,
                "schema", Map.of("type", "string", "example", example)
        );
    }
}
