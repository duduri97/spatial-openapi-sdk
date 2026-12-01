package io.github.duduri97.spatial.gis;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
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

    private final SpatialFeatureRepository featureRepository;
    private final PublishedLayerService publishedLayerService;
    private final CoordinateTransformService transformService;
    private final ObjectMapper objectMapper;

    public OgcFeaturesController(
            SpatialFeatureRepository featureRepository,
            PublishedLayerService publishedLayerService,
            CoordinateTransformService transformService,
            ObjectMapper objectMapper) {
        this.featureRepository = featureRepository;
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

    @GetMapping("/collections/{collectionId}/items")
    public ResponseEntity<Map<String, Object>> items(
            @PathVariable String collectionId,
            @RequestParam(required = false) String bbox,
            @RequestParam(name = "bbox-crs", defaultValue = "EPSG:4326") String bboxCrs,
            @RequestParam(defaultValue = "EPSG:4326") String crs,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(required = false) String layer) {

        int safeLimit = Math.max(1, Math.min(limit, 500));
        int safeOffset = Math.max(0, offset);
        String targetCrs = transformService.normalizeCrs(crs);
        double[] wgs84Bbox = parseBboxToWgs84(bbox, bboxCrs);

        List<Map<String, Object>> allMatched = switch (collectionId) {
            case "spatial-features" -> loadSpatialFeatureItems(layer, wgs84Bbox, targetCrs);
            case "equipment-safety-zones" -> loadSafetyZoneItems(wgs84Bbox, targetCrs);
            default -> throw new NoSuchElementException("Unknown OGC collection: " + collectionId);
        };

        int fromIdx = Math.min(safeOffset, allMatched.size());
        int toIdx = Math.min(fromIdx + safeLimit, allMatched.size());
        List<Map<String, Object>> page = allMatched.subList(fromIdx, toIdx);

        List<Map<String, String>> links = new ArrayList<>();
        links.add(link("/openapi/ogc/collections/" + collectionId + "/items?crs=" + targetCrs + "&limit=" + safeLimit + "&offset=" + safeOffset,
                "self", "application/geo+json", "Current page"));
        if (toIdx < allMatched.size()) {
            links.add(link("/openapi/ogc/collections/" + collectionId + "/items?crs=" + targetCrs + "&limit=" + safeLimit + "&offset=" + toIdx,
                    "next", "application/geo+json", "Next page"));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "FeatureCollection");
        body.put("crs", targetCrs);
        body.put("numberMatched", allMatched.size());
        body.put("numberReturned", page.size());
        body.put("timeStamp", Instant.now().toString());
        body.put("features", page);
        body.put("links", links);

        return ResponseEntity.ok()
                .header("Content-Crs", transformService.toOgcCrsHeader(targetCrs))
                .body(body);
    }

    private List<Map<String, Object>> loadSpatialFeatureItems(String layer, double[] bbox, String targetCrs) {
        String normalizedLayer = (layer == null || layer.isBlank() || "ALL".equalsIgnoreCase(layer))
                ? null : layer.trim().toUpperCase();
        List<SpatialFeature> rows = featureRepository.findInBoundingBox(
                normalizedLayer, bbox[0], bbox[1], bbox[2], bbox[3]);

        return rows.stream().map(f -> {
            var pt = transformService.transform(f.getLongitude(), f.getLatitude(), "EPSG:4326", targetCrs);
            Map<String, Object> props = new LinkedHashMap<>();
            props.put("id", f.getId());
            props.put("layerCode", f.getLayerCode());
            props.put("name", f.getName());
            props.put("category", f.getCategory());
            props.put("elevation", f.getElevation());
            props.put("description", f.getDescription());

            Map<String, Object> geom = new LinkedHashMap<>();
            geom.put("type", "Point");
            geom.put("coordinates", List.of(pt.x(), pt.y(), f.getElevation()));

            Map<String, Object> feat = new LinkedHashMap<>();
            feat.put("type", "Feature");
            feat.put("id", f.getId());
            feat.put("geometry", geom);
            feat.put("properties", props);
            return feat;
        }).toList();
    }

    private List<Map<String, Object>> loadSafetyZoneItems(double[] bbox, String targetCrs) {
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
                if (maxLon < bbox[0] || minLon > bbox[2] || maxLat < bbox[1] || minLat > bbox[3]) {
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

    private double[] parseBboxToWgs84(String bbox, String bboxCrs) {
        if (bbox == null || bbox.isBlank()) {
            return new double[]{-180.0, -90.0, 180.0, 90.0};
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
            return new double[]{
                    Math.min(p1.x(), p2.x()),
                    Math.min(p1.y(), p2.y()),
                    Math.max(p1.x(), p2.x()),
                    Math.max(p1.y(), p2.y())
            };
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
