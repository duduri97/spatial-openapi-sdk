package io.github.duduri97.spatial.gis;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/openapi/v1")
public class SpatialOpenApiController {

    private static final Pattern SAFE_FILENAME = Pattern.compile("[^A-Za-z0-9_-]");

    private final SpatialFeatureRepository featureRepository;
    private final CoordinateTransformService transformService;

    public SpatialOpenApiController(
            SpatialFeatureRepository featureRepository,
            CoordinateTransformService transformService) {
        this.featureRepository = featureRepository;
        this.transformService = transformService;
    }

    @GetMapping("/transform")
    public CoordinateTransformService.Point2D transform(
            @RequestParam double x,
            @RequestParam double y,
            @RequestParam(defaultValue = "EPSG:4326") String from,
            @RequestParam(defaultValue = "EPSG:3857") String to) {
        return transformService.transform(x, y, from, to);
    }

    @GetMapping("/transform/local-origin")
    public CoordinateTransformService.LocalOriginResult transformLocalOrigin(
            @RequestParam double lon,
            @RequestParam double lat,
            @RequestParam(defaultValue = "0.0") double elevation,
            @RequestParam(defaultValue = "126.9780") double anchorLon,
            @RequestParam(defaultValue = "37.5665") double anchorLat,
            @RequestParam(defaultValue = "EPSG:5179") String crs) {
        return transformService.toLocalOrigin(lon, lat, elevation, anchorLon, anchorLat, crs);
    }

    @GetMapping("/layers")
    public List<Map<String, Object>> layers() {
        return featureRepository.countByLayer().stream()
                .map(row -> Map.<String, Object>of(
                        "layerCode", row[0],
                        "featureCount", row[1]
                ))
                .toList();
    }

    @GetMapping("/features/geojson")
    public Map<String, Object> featuresGeoJson(
            @RequestParam(required = false) String layer,
            @RequestParam(defaultValue = "-180") double minLon,
            @RequestParam(defaultValue = "-90") double minLat,
            @RequestParam(defaultValue = "180") double maxLon,
            @RequestParam(defaultValue = "90") double maxLat) {
        String normalizedLayer = (layer == null || layer.isBlank() || "ALL".equalsIgnoreCase(layer))
                ? null : layer.trim().toUpperCase();
        List<SpatialFeature> features = featureRepository.findInBoundingBox(
                normalizedLayer, minLon, minLat, maxLon, maxLat);

        List<Map<String, Object>> geoFeatures = features.stream()
                .map(this::toGeoJsonFeature)
                .toList();

        Map<String, Object> collection = new LinkedHashMap<>();
        collection.put("type", "FeatureCollection");
        collection.put("count", geoFeatures.size());
        collection.put("crs", "EPSG:4326");
        collection.put("features", geoFeatures);
        return collection;
    }

    @GetMapping("/features/nearby")
    public Map<String, Object> nearby(
            @RequestParam double lon,
            @RequestParam double lat,
            @RequestParam(defaultValue = "3000") double radiusMeters,
            @RequestParam(required = false) String layer) {
        if (radiusMeters <= 0 || radiusMeters > 50_000) {
            throw new IllegalArgumentException("radiusMeters must be between 1 and 50000");
        }

        // Fast bounding-box pre-filter before exact Haversine distance calculation
        double latDelta = radiusMeters / 111_320.0;
        double lonDelta = radiusMeters / (111_320.0 * Math.max(0.1, Math.cos(Math.toRadians(lat))));
        String normalizedLayer = (layer == null || layer.isBlank() || "ALL".equalsIgnoreCase(layer))
                ? null : layer.trim().toUpperCase();

        List<SpatialFeature> candidates = featureRepository.findInBoundingBox(
                normalizedLayer, lon - lonDelta, lat - latDelta, lon + lonDelta, lat + latDelta);

        List<Map<String, Object>> results = candidates.stream()
                .map(f -> {
                    double dist = transformService.haversineMeters(lon, lat, f.getLongitude(), f.getLatitude());
                    return Map.entry(f, dist);
                })
                .filter(e -> e.getValue() <= radiusMeters)
                .sorted(Comparator.comparingDouble(Map.Entry::getValue))
                .map(e -> {
                    Map<String, Object> item = toGeoJsonFeature(e.getKey());
                    @SuppressWarnings("unchecked")
                    Map<String, Object> props = (Map<String, Object>) item.get("properties");
                    props.put("distanceMeters", Math.round(e.getValue() * 10.0) / 10.0);
                    return item;
                })
                .toList();

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("type", "FeatureCollection");
        response.put("center", List.of(lon, lat));
        response.put("radiusMeters", radiusMeters);
        response.put("count", results.size());
        response.put("features", results);
        return response;
    }

    /**
     * Bounded-heap chunked streaming export (NDJSON / UTF-8 BOM CSV) with CWE-113 header-splitting sanitization,
     * CWE-190 Math.multiplyExact overflow guard, and spreadsheet formula-injection neutralization.
     */
    @GetMapping("/features/export")
    public ResponseEntity<StreamingResponseBody> exportFeaturesStream(
            @RequestParam(defaultValue = "ndjson") String format,
            @RequestParam(required = false) String layer,
            @RequestParam(defaultValue = "spatial-export") String filename,
            @RequestParam(defaultValue = "1") int repeatMultiplier) {

        if (repeatMultiplier < 1 || repeatMultiplier > 200) {
            throw new IllegalArgumentException("repeatMultiplier must be between 1 and 200");
        }
        boolean csvMode = "csv".equalsIgnoreCase(format);
        if (!csvMode && !"ndjson".equalsIgnoreCase(format)) {
            throw new IllegalArgumentException("Supported export formats: ndjson, csv");
        }

        String normalizedLayer = (layer == null || layer.isBlank() || "ALL".equalsIgnoreCase(layer))
                ? null : layer.trim().toUpperCase();
        List<SpatialFeature> features = featureRepository.findInBoundingBox(normalizedLayer, -180, -90, 180, 90);
        int estimatedRows = Math.multiplyExact(features.size(), repeatMultiplier);

        // CWE-113 defense: strip CR/LF and all non-alphanumeric characters from filename
        String cleanBase = SAFE_FILENAME.matcher(filename == null ? "" : filename).replaceAll("");
        if (cleanBase.isEmpty()) {
            cleanBase = "spatial-export";
        }
        if (cleanBase.length() > 32) {
            cleanBase = cleanBase.substring(0, 32);
        }
        String ext = csvMode ? ".csv" : ".ndjson";

        StreamingResponseBody stream = outputStream -> {
            BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(outputStream, StandardCharsets.UTF_8), 8192);
            if (csvMode) {
                writer.write('\uFEFF');
                writer.write("id,layerCode,name,category,longitude,latitude,elevation\r\n");
            }
            for (int r = 0; r < repeatMultiplier; r++) {
                for (SpatialFeature f : features) {
                    if (csvMode) {
                        writer.write(csvCell(String.valueOf(f.getId())) + ","
                                + csvCell(f.getLayerCode()) + ","
                                + csvCell(f.getName()) + ","
                                + csvCell(f.getCategory()) + ","
                                + f.getLongitude() + ","
                                + f.getLatitude() + ","
                                + f.getElevation() + "\r\n");
                    } else {
                        writer.write("{\"id\":" + f.getId()
                                + ",\"layerCode\":\"" + escapeJson(f.getLayerCode())
                                + "\",\"name\":\"" + escapeJson(f.getName())
                                + "\",\"coordinates\":[" + f.getLongitude() + "," + f.getLatitude() + "," + f.getElevation() + "]}\n");
                    }
                }
                writer.flush();
            }
        };

        MediaType contentType = csvMode
                ? MediaType.parseMediaType("text/csv;charset=UTF-8")
                : MediaType.parseMediaType("application/x-ndjson;charset=UTF-8");

        return ResponseEntity.ok()
                .contentType(contentType)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + cleanBase + ext + "\"")
                .header("X-Estimated-Rows", String.valueOf(estimatedRows))
                .body(stream);
    }

    private static String csvCell(String raw) {
        String s = raw == null ? "" : raw;
        if (!s.isEmpty() && "=+-@\t\r\n".indexOf(s.charAt(0)) >= 0) {
            s = "'" + s;
        }
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    private static String escapeJson(String raw) {
        if (raw == null) return "";
        return raw.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", "\\r")
                .replace("\n", "\\n")
                .replace("\t", "\\t");
    }

    private Map<String, Object> toGeoJsonFeature(SpatialFeature f) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("id", f.getId());
        properties.put("layerCode", f.getLayerCode());
        properties.put("name", f.getName());
        properties.put("category", f.getCategory());
        properties.put("elevation", f.getElevation());
        properties.put("description", f.getDescription());

        Map<String, Object> geometry = new LinkedHashMap<>();
        geometry.put("type", "Point");
        geometry.put("coordinates", List.of(f.getLongitude(), f.getLatitude(), f.getElevation()));

        Map<String, Object> feature = new LinkedHashMap<>();
        feature.put("type", "Feature");
        feature.put("id", f.getId());
        feature.put("geometry", geometry);
        feature.put("properties", properties);
        return feature;
    }
}
