package io.github.duduri97.spatial.gis;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Standard OGC API - Features (Part 1: Core 1.0 & Part 2: CRS by Reference 1.0) controller.
 * Protected under /openapi/* so API key auth, Token Bucket rate limiting, and rollup telemetry apply uniformly.
 */
@RestController
@RequestMapping("/openapi/ogc")
public class OgcFeaturesController {

    private static final List<String> SUPPORTED_CRS_URIS = List.of(
            "http://www.opengis.net/def/crs/OGC/1.3/CRS84",
            "http://www.opengis.net/def/crs/EPSG/0/4326",
            "http://www.opengis.net/def/crs/EPSG/0/3857",
            "http://www.opengis.net/def/crs/EPSG/0/5179",
            "http://www.opengis.net/def/crs/EPSG/0/5186"
    );

    /** @param matched null when it was not counted
     *  @param next    query parameter of the next page, null on the last one */
    private record ItemPage(List<Map<String, Object>> features, Long matched, String next) {
    }

    private final FeatureReader features;
    private final PublishedLayerService publishedLayerService;
    private final CoordinateTransformService transformService;
    private final ObjectMapper objectMapper;

    public OgcFeaturesController(
            FeatureReader features,
            PublishedLayerService publishedLayerService,
            CoordinateTransformService transformService,
            ObjectMapper objectMapper) {
        this.features = features;
        this.publishedLayerService = publishedLayerService;
        this.transformService = transformService;
        this.objectMapper = objectMapper;
    }

    @GetMapping
    public Map<String, Object> landingPage() {
        return Map.of(
                "title", "Spatial OpenAPI & OGC Features Gateway",
                "description", "OGC API - Features Part 1 (Core) & Part 2 (CRS) service with EPSG:4326/3857/5179/5186 support",
                "links", List.of(
                        link("/openapi/ogc", "self", "application/json", "Landing page"),
                        link("/v3/api-docs", "service-desc", "application/vnd.oai.openapi+json;version=3.0", "OpenAPI 3.0 definition"),
                        link("/swagger-ui.html", "service-doc", "text/html", "Interactive API documentation"),
                        link("/openapi/ogc/conformance", "conformance", "application/json", "OGC conformance classes"),
                        link("/openapi/ogc/collections", "data", "application/json", "Feature collections")
                )
        );
    }

    @GetMapping("/conformance")
    public Map<String, Object> conformance() {
        return Map.of("conformsTo", List.of(
                "http://www.opengis.net/spec/ogcapi-features-1/1.0/conf/core",
                "http://www.opengis.net/spec/ogcapi-features-1/1.0/conf/oas30",
                "http://www.opengis.net/spec/ogcapi-features-1/1.0/conf/geojson",
                "http://www.opengis.net/spec/ogcapi-features-2/1.0/conf/crs"
        ));
    }

    @GetMapping("/collections")
    public Map<String, Object> collections() {
        return Map.of(
                "collections", List.of(
                        collectionMeta("spatial-features", "Urban Spatial Facilities & Sensors", "Point features across LANDMARK, TRANSIT, PARK, and SENSOR layers"),
                        collectionMeta("equipment-safety-zones", "QA-Verified Equipment Safety Zones", "Polygon safety boundaries published from spatial-data-qa")
                ),
                "crs", SUPPORTED_CRS_URIS,
                "links", List.of(link("/openapi/ogc/collections", "self", "application/json", "Feature collections"))
        );
    }

    @GetMapping("/collections/{collectionId}")
    public Map<String, Object> collectionById(@PathVariable String collectionId) {
        return switch (collectionId) {
            case "spatial-features" -> collectionMeta("spatial-features", "Urban Spatial Facilities & Sensors", "Point features across LANDMARK, TRANSIT, PARK, and SENSOR layers");
            case "equipment-safety-zones" -> collectionMeta("equipment-safety-zones", "QA-Verified Equipment Safety Zones", "Polygon safety boundaries published from spatial-data-qa");
            default -> throw new NoSuchElementException("Unknown OGC collection: " + collectionId);
        };
    }

    /**
     * Page through with the "next" link. It continues after the last id (`after`), so late pages cost no more than early ones.
     * numberMatched is left out on those pages, as the standard allows: counting costs more than the page itself.
     */
    @GetMapping("/collections/{collectionId}/items")
    public ResponseEntity<Map<String, Object>> items(
            @PathVariable String collectionId,
            @RequestParam(required = false) String bbox,
            @RequestParam(name = "bbox-crs", defaultValue = "EPSG:4326") String bboxCrs,
            @RequestParam(defaultValue = "EPSG:4326") String crs,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(required = false) Integer offset,
            @RequestParam(required = false) Long after,
            @RequestParam(required = false) String layer) {

        if (after != null && offset != null) {
            throw new IllegalArgumentException("Use either after or offset, not both");
        }
        int safeLimit = Math.clamp(limit, 1, 500);
        int safeOffset = offset == null ? 0 : Math.max(0, offset);
        String targetCrs = transformService.normalizeCrs(crs);
        FeatureFilter.Box box = parseBboxToWgs84(bbox, bboxCrs);

        ItemPage page = switch (collectionId) {
            case "spatial-features" -> spatialFeaturePage(new FeatureFilter(layer, box), after, safeOffset, safeLimit, targetCrs);
            case "equipment-safety-zones" -> safetyZonePage(box, after, safeOffset, safeLimit, targetCrs);
            default -> throw new NoSuchElementException("Unknown OGC collection: " + collectionId);
        };

        // The next page must ask the same question, so every filter goes into the links.
        UriComponentsBuilder query = UriComponentsBuilder.fromPath("/openapi/ogc/collections/{collectionId}/items")
                .queryParam("crs", "{crs}").queryParam("limit", safeLimit);
        Map<String, Object> values = new HashMap<>(Map.of("collectionId", collectionId, "crs", targetCrs));
        if (bbox != null && !bbox.isBlank()) {
            query.queryParam("bbox", "{bbox}").queryParam("bbox-crs", "{bboxCrs}");
            values.put("bbox", bbox);
            values.put("bboxCrs", bboxCrs);
        }
        if (layer != null && !layer.isBlank()) {
            query.queryParam("layer", "{layer}");
            values.put("layer", layer);
        }
        String self = after != null ? "after=" + after : "offset=" + safeOffset;
        String base = query.encode().buildAndExpand(values).toUriString();
        List<Map<String, String>> links = new ArrayList<>();
        links.add(link(base + "&" + self, "self", "application/geo+json", "Current page"));
        if (page.next() != null) {
            links.add(link(base + "&" + page.next(), "next", "application/geo+json", "Next page"));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "FeatureCollection");
        body.put("crs", targetCrs);
        if (page.matched() != null) {
            body.put("numberMatched", page.matched());
        }
        body.put("numberReturned", page.features().size());
        body.put("timeStamp", Instant.now().toString());
        body.put("features", page.features());
        body.put("links", links);

        return ResponseEntity.ok()
                .header("Content-Crs", transformService.toOgcCrsHeader(targetCrs))
                .body(body);
    }

    private ItemPage spatialFeaturePage(FeatureFilter filter, Long after, int offset, int limit, String targetCrs) {
        FeatureReader.Slice slice = after != null
                ? features.after(filter, after, limit)
                : features.skipping(filter, offset, limit);
        List<Map<String, Object>> items = slice.rows().stream().map(f -> {
            var pt = transformService.transform(f.longitude(), f.latitude(), "EPSG:4326", targetCrs);
            return f.toGeoJson(pt.x(), pt.y());
        }).toList();
        return new ItemPage(items,
                after == null ? features.extent(filter).count() : null,
                slice.more() ? "after=" + slice.lastId() : null);
    }

    /** Published zones are one small list in memory without numeric ids, so their pages go by offset. */
    private ItemPage safetyZonePage(FeatureFilter.Box box, Long after, int offset, int limit, String targetCrs) {
        if (after != null) {
            throw new IllegalArgumentException("equipment-safety-zones is paged with offset, not after");
        }
        List<Map<String, Object>> all = loadSafetyZoneItems(box, targetCrs);
        int from = Math.min(offset, all.size());
        int to = Math.min(from + limit, all.size());
        return new ItemPage(all.subList(from, to), (long) all.size(), to < all.size() ? "offset=" + to : null);
    }

    private List<Map<String, Object>> loadSafetyZoneItems(FeatureFilter.Box box, String targetCrs) {
        Map<String, Object> snap = publishedLayerService.getPublishedLayer("equipment-safety-zones");
        JsonNode featuresNode = objectMapper.valueToTree(snap.get("features"));
        List<Map<String, Object>> out = new ArrayList<>();
        if (!featuresNode.isArray()) {
            return out;
        }

        for (JsonNode f : featuresNode) {
            Map<String, Object> feat = new LinkedHashMap<>();
            feat.put("type", "Feature");
            feat.put("id", f.path("id").asString("zone"));

            JsonNode geomNode = f.path("geometry");
            if ("Polygon".equals(geomNode.path("type").asString()) && geomNode.path("coordinates").isArray()) {
                double minLon = Double.POSITIVE_INFINITY;
                double minLat = Double.POSITIVE_INFINITY;
                double maxLon = Double.NEGATIVE_INFINITY;
                double maxLat = Double.NEGATIVE_INFINITY;
                List<List<List<Double>>> rings = new ArrayList<>();
                for (JsonNode ringNode : geomNode.path("coordinates")) {
                    List<List<Double>> transformedRing = new ArrayList<>();
                    for (JsonNode coord : ringNode) {
                        if (coord.isArray() && coord.size() >= 2) {
                            double lon = coord.get(0).asDouble();
                            double lat = coord.get(1).asDouble();
                            minLon = Math.min(minLon, lon);
                            minLat = Math.min(minLat, lat);
                            maxLon = Math.max(maxLon, lon);
                            maxLat = Math.max(maxLat, lat);
                            var pt = transformService.transform(lon, lat, "EPSG:4326", targetCrs);
                            transformedRing.add(List.of(pt.x(), pt.y()));
                        }
                    }
                    rings.add(transformedRing);
                }
                if (box != null && (maxLon < box.minLon() || minLon > box.maxLon() || maxLat < box.minLat() || minLat > box.maxLat())) {
                    continue;
                }
                feat.put("geometry", Map.of("type", "Polygon", "coordinates", rings));
            } else {
                feat.put("geometry", null);
            }

            Map<String, Object> props = new LinkedHashMap<>();
            JsonNode propsNode = f.path("properties");
            if (propsNode.isObject()) {
                propsNode.properties().forEach(entry -> props.put(entry.getKey(), entry.getValue().asString()));
            }
            props.put("versionId", snap.get("versionId"));
            props.put("revision", snap.get("revision"));
            feat.put("properties", props);
            out.add(feat);
        }
        return out;
    }

    /** null when there is no bbox */
    private FeatureFilter.Box parseBboxToWgs84(String bbox, String bboxCrs) {
        if (bbox == null || bbox.isBlank()) {
            return null;
        }
        String[] parts = bbox.split(",");
        if (parts.length != 4) {
            throw new IllegalArgumentException("bbox must have 4 comma-separated numbers: minX,minY,maxX,maxY");
        }
        try {
            double x1 = Double.parseDouble(parts[0].trim());
            double y1 = Double.parseDouble(parts[1].trim());
            double x2 = Double.parseDouble(parts[2].trim());
            double y2 = Double.parseDouble(parts[3].trim());
            var p1 = transformService.transform(x1, y1, bboxCrs, "EPSG:4326");
            var p2 = transformService.transform(x2, y2, bboxCrs, "EPSG:4326");
            return new FeatureFilter.Box(
                    Math.min(p1.x(), p2.x()),
                    Math.min(p1.y(), p2.y()),
                    Math.max(p1.x(), p2.x()),
                    Math.max(p1.y(), p2.y())
            );
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("bbox contains invalid number", ex);
        }
    }

    private Map<String, Object> collectionMeta(String id, String title, String description) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("title", title);
        m.put("description", description);
        m.put("itemType", "feature");
        m.put("storageCrs", "http://www.opengis.net/def/crs/EPSG/0/4326");
        m.put("crs", SUPPORTED_CRS_URIS);
        m.put("extent", Map.of(
                "spatial", Map.of(
                        "bbox", List.of(List.of(126.85, 37.45, 127.20, 37.65)),
                        "crs", "http://www.opengis.net/def/crs/OGC/1.3/CRS84"
                )
        ));
        m.put("links", List.of(
                link("/openapi/ogc/collections/" + id, "self", "application/json", title),
                link("/openapi/ogc/collections/" + id + "/items", "items", "application/geo+json", title + " items")
        ));
        return m;
    }

    private Map<String, String> link(String href, String rel, String type, String title) {
        return Map.of("href", href, "rel", rel, "type", type, "title", title);
    }
}
