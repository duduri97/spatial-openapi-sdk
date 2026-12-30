package io.github.duduri97.spatial.gis;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/openapi/v1")
public class SpatialOpenApiController {

    private static final Pattern SAFE_FILENAME = Pattern.compile("[^A-Za-z0-9_-]");

    private static final int MAX_GEOJSON_FEATURES = 5_000;
    private static final int MAX_NEARBY_FEATURES = 1_000;
    private static final int EXPORT_CHUNK = 2_000;
    private static final long MAX_EXPORT_ROWS = 2_000_000;

    private final SpatialFeatureRepository featureRepository;
    private final FeatureReader features;
    private final NearbySearch nearbySearch;
    private final CoordinateTransformService transformService;

    public SpatialOpenApiController(
            SpatialFeatureRepository featureRepository,
            FeatureReader features,
            NearbySearch nearbySearch,
            CoordinateTransformService transformService) {
        this.featureRepository = featureRepository;
        this.features = features;
        this.nearbySearch = nearbySearch;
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
            @RequestParam(defaultValue = "90") double maxLat,
            @RequestParam(defaultValue = "1000") int limit) {
        FeatureFilter filter = new FeatureFilter(layer, new FeatureFilter.Box(minLon, minLat, maxLon, maxLat));
        FeatureReader.Slice slice = features.after(filter, 0, Math.clamp(limit, 1, MAX_GEOJSON_FEATURES));

        Map<String, Object> collection = new LinkedHashMap<>();
        collection.put("type", "FeatureCollection");
        collection.put("count", slice.rows().size());
        collection.put("truncated", slice.more());
        collection.put("crs", "EPSG:4326");
        collection.put("features", slice.rows().stream().map(f -> f.toGeoJson(f.longitude(), f.latitude())).toList());
        return collection;
    }

    @GetMapping("/features/nearby")
    public Map<String, Object> nearby(
            @RequestParam double lon,
            @RequestParam double lat,
            @RequestParam(defaultValue = "3000") double radiusMeters,
            @RequestParam(required = false) String layer,
            @RequestParam(defaultValue = "100") int limit) {
        if (!(radiusMeters > 0 && radiusMeters <= 50_000)) {
            throw new IllegalArgumentException("radiusMeters must be between 1 and 50000");
        }
        if (!(Math.abs(lon) <= 180 && Math.abs(lat) <= 90)) {
            throw new IllegalArgumentException("lon must be between -180 and 180, lat between -90 and 90");
        }
        int most = Math.clamp(limit, 1, MAX_NEARBY_FEATURES);
        List<NearbySearch.Found> found = nearbySearch.nearest(
                lon, lat, radiusMeters, new FeatureFilter(layer, null).layer(), most + 1);
        List<Map<String, Object>> results = found.stream().limit(most).map(this::toNearbyFeature).toList();

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("type", "FeatureCollection");
        response.put("center", List.of(lon, lat));
        response.put("radiusMeters", radiusMeters);
        response.put("count", results.size());
        response.put("truncated", found.size() > most);
        response.put("features", results);
        return response;
    }

    /**
     * Streams NDJSON or CSV (UTF-8 BOM). Rows are read EXPORT_CHUNK at a time and no DB connection is held while they
     * are sent, so a slow download costs neither memory nor a connection. In return it is not one snapshot: rows added
     * after the start are left out, but a change during the download can show up.
     * CWE-113 header splitting and spreadsheet formula injection are neutralized.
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

        FeatureFilter filter = new FeatureFilter(layer, null);
        FeatureReader.Extent extent = features.extent(filter);
        long estimatedRows = extent.count() * repeatMultiplier;
        if (estimatedRows > MAX_EXPORT_ROWS) {
            throw new IllegalArgumentException("Too many rows to export: " + estimatedRows + " (at most " + MAX_EXPORT_ROWS + ")");
        }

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
                long after = 0;
                while (after < extent.lastId()) {
                    List<FeatureRow> rows = features.between(filter, after, extent.lastId(), EXPORT_CHUNK);
                    if (rows.isEmpty()) {
                        break;
                    }
                    for (FeatureRow f : rows) {
                        writer.write(csvMode ? csvLine(f) : jsonLine(f));
                    }
                    writer.flush();
                    after = rows.getLast().id();
                }
            }
            writer.flush(); // the CSV header, when there was no row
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

    private static String csvLine(FeatureRow f) {
        return csvCell(String.valueOf(f.id())) + ","
                + csvCell(f.layerCode()) + ","
                + csvCell(f.name()) + ","
                + csvCell(f.category()) + ","
                + f.longitude() + ","
                + f.latitude() + ","
                + f.elevation() + "\r\n";
    }

    private static String jsonLine(FeatureRow f) {
        return "{\"id\":" + f.id()
                + ",\"layerCode\":\"" + escapeJson(f.layerCode())
                + "\",\"name\":\"" + escapeJson(f.name())
                + "\",\"coordinates\":[" + f.longitude() + "," + f.latitude() + "," + f.elevation() + "]}\n";
    }

    private Map<String, Object> toNearbyFeature(NearbySearch.Found found) {
        FeatureRow f = found.feature();
        Map<String, Object> feature = f.toGeoJson(f.longitude(), f.latitude());
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) feature.get("properties");
        properties.put("distanceMeters", Math.round(found.meters() * 10.0) / 10.0);
        return feature;
    }
}
