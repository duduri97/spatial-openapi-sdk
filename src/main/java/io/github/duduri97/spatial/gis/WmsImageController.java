package io.github.duduri97.spatial.gis;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Built-in OGC WMS 1.1.1 / 1.3.0 compatible 2D raster map endpoint (/geoserver/spatial/wms)
 * with revision-aware ETag (304 Not Modified), bounded LRU tile cache, EPSG:4326/3857/5179/5186 support,
 * and BBox-indexed GetFeatureInfo lookup.
 */
@RestController
@RequestMapping("/geoserver/spatial/wms")
public class WmsImageController {

    static {
        System.setProperty("java.awt.headless", "true");
    }

    private final SpatialFeatureRepository featureRepository;
    private final CoordinateTransformService transformService;
    private final WmsTileCacheService tileCacheService;

    public WmsImageController(
            SpatialFeatureRepository featureRepository,
            CoordinateTransformService transformService,
            WmsTileCacheService tileCacheService) {
        this.featureRepository = featureRepository;
        this.transformService = transformService;
        this.tileCacheService = tileCacheService;
    }

    @GetMapping
    public ResponseEntity<?> handleWms(
            @RequestParam Map<String, String> params,
            @RequestHeader(name = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) throws IOException {
        String request = getParam(params, "REQUEST", "GetMap");
        if ("GetCapabilities".equalsIgnoreCase(request)) {
            String xml = """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <WMS_Capabilities version="1.3.0">
                      <Service><Name>WMS</Name><Title>Spatial OpenAPI Built-in GeoServer WMS</Title></Service>
                      <Capability>
                        <Layer>
                          <Title>Spatial Layers</Title>
                          <CRS>EPSG:3857</CRS>
                          <CRS>EPSG:4326</CRS>
                          <CRS>EPSG:5179</CRS>
                          <CRS>EPSG:5186</CRS>
                          <Layer queryable="1">
                            <Name>spatial:spatial_features</Name>
                            <Title>Spatial Facilities &amp; Sensors</Title>
                          </Layer>
                        </Layer>
                      </Capability>
                    </WMS_Capabilities>
                    """;
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_XML)
                    .body(xml);
        }

        if ("GetFeatureInfo".equalsIgnoreCase(request)) {
            return handleGetFeatureInfo(params);
        }

        return handleGetMap(params, ifNoneMatch);
    }

    private ResponseEntity<byte[]> handleGetMap(Map<String, String> params, String ifNoneMatch) throws IOException {
        int width = clamp(parseInt(getParam(params, "WIDTH", "512"), 512), 64, 2048);
        int height = clamp(parseInt(getParam(params, "HEIGHT", "512"), 512), 64, 2048);
        String rawCrs = getParam(params, "CRS", getParam(params, "SRS", "EPSG:3857"));
        String normalizedCrs = transformService.normalizeCrs(rawCrs);
        String bboxStr = getParam(params, "BBOX", "14120000,4505000,14155000,4530000");
        String layers = getParam(params, "LAYERS", "spatial:spatial_features");
        boolean transparent = "true".equalsIgnoreCase(getParam(params, "TRANSPARENT", "true"));

        double[] bbox = parseBboxToWgs84(bboxStr, normalizedCrs);
        String layerFilter = extractLayerFilter(layers);
        long epoch = tileCacheService.currentEpoch();
        String cacheKey = tileCacheService.buildCacheKey(epoch, width, height, normalizedCrs, bbox, layerFilter, transparent);
        String etag = tileCacheService.computeEtag(epoch, cacheKey);

        WmsTileCacheService.CachedTile cached = tileCacheService.getIfFresh(cacheKey);
        if (cached != null) {
            if (ifNoneMatch != null && ifNoneMatch.equals(cached.etag())) {
                tileCacheService.recordNotModified();
                return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                        .header(HttpHeaders.ETAG, cached.etag())
                        .header("X-Tile-Cache", "HIT")
                        .build();
            }
            tileCacheService.recordHit();
            return ResponseEntity.ok()
                    .header(HttpHeaders.ETAG, cached.etag())
                    .header(HttpHeaders.CACHE_CONTROL, "public, max-age=60, stale-if-error=300")
                    .header("X-Tile-Cache", "HIT")
                    .contentType(MediaType.IMAGE_PNG)
                    .body(cached.pngBytes());
        }

        double minLon = bbox[0], minLat = bbox[1], maxLon = bbox[2], maxLat = bbox[3];
        double spanLon = Math.max(1e-6, maxLon - minLon);
        double spanLat = Math.max(1e-6, maxLat - minLat);

        byte[] pngBytes;
        try {
            pngBytes = renderTilePng(width, height, transparent, layerFilter, minLon, minLat, maxLon, maxLat, spanLon, spanLat);
        } catch (RuntimeException | IOException ex) {
            WmsTileCacheService.CachedTile stale = tileCacheService.getStaleIfError(cacheKey);
            if (stale != null) {
                return ResponseEntity.ok()
                        .header(HttpHeaders.ETAG, stale.etag())
                        .header(HttpHeaders.CACHE_CONTROL, "public, max-age=60, stale-if-error=300")
                        .header("Warning", "111 - \"Revalidation Failed: serving stale-if-error tile\"")
                        .header("X-Tile-Cache", "STALE_IF_ERROR")
                        .contentType(MediaType.IMAGE_PNG)
                        .body(stale.pngBytes());
            }
            throw ex;
        }
        tileCacheService.putTile(epoch, cacheKey, etag, pngBytes);

        return ResponseEntity.ok()
                .header(HttpHeaders.ETAG, etag)
                .header(HttpHeaders.CACHE_CONTROL, "public, max-age=60, stale-if-error=300")
                .header("X-Tile-Cache", "MISS")
                .contentType(MediaType.IMAGE_PNG)
                .body(pngBytes);
    }

    private byte[] renderTilePng(
            int width, int height, boolean transparent, String layerFilter,
            double minLon, double minLat, double maxLon, double maxLat, double spanLon, double spanLat) throws IOException {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            if (!transparent) {
                g.setColor(new Color(15, 23, 42));
                g.fillRect(0, 0, width, height);
            }

            drawTwinZoneOverlay(g, width, height, minLon, maxLat, spanLon, spanLat);

            List<SpatialFeature> features = featureRepository.findInBoundingBox(
                    layerFilter, minLon - 0.02, minLat - 0.02, maxLon + 0.02, maxLat + 0.02);

            g.setFont(new Font("SansSerif", Font.BOLD, 11));
            for (SpatialFeature f : features) {
                int px = (int) Math.round(((f.getLongitude() - minLon) / spanLon) * width);
                int py = (int) Math.round(((maxLat - f.getLatitude()) / spanLat) * height);

                Color fill = colorForLayer(f.getLayerCode());
                g.setColor(new Color(fill.getRed(), fill.getGreen(), fill.getBlue(), 70));
                g.fillOval(px - 12, py - 12, 24, 24);

                g.setColor(fill);
                g.fillOval(px - 6, py - 6, 12, 12);
                g.setColor(new Color(15, 23, 42));
                g.setStroke(new BasicStroke(2f));
                g.drawOval(px - 6, py - 6, 12, 12);

                String label = f.getName();
                g.setColor(new Color(15, 23, 42, 210));
                g.fillRoundRect(px + 8, py - 9, g.getFontMetrics().stringWidth(label) + 8, 16, 6, 6);
                g.setColor(new Color(248, 250, 252));
                g.drawString(label, px + 12, py + 3);
            }
        } finally {
            g.dispose();
        }

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return baos.toByteArray();
    }

    private ResponseEntity<Map<String, Object>> handleGetFeatureInfo(Map<String, String> params) {
        int width = clamp(parseInt(getParam(params, "WIDTH", "512"), 512), 1, 4096);
        int height = clamp(parseInt(getParam(params, "HEIGHT", "512"), 512), 1, 4096);
        int x = parseInt(getParam(params, "I", getParam(params, "X", "256")), 256);
        int y = parseInt(getParam(params, "J", getParam(params, "Y", "256")), 256);
        String normalizedCrs = transformService.normalizeCrs(
                getParam(params, "CRS", getParam(params, "SRS", "EPSG:3857")));
        String bboxStr = getParam(params, "BBOX", "14120000,4505000,14155000,4530000");

        double[] bbox = parseBboxToWgs84(bboxStr, normalizedCrs);
        double lon = bbox[0] + ((double) x / width) * (bbox[2] - bbox[0]);
        double lat = bbox[3] - ((double) y / height) * (bbox[3] - bbox[1]);

        // Use indexed BBox pre-filter (~2.5 km search window) instead of full-table findAll()
        double latDelta = 2_500.0 / 111_320.0;
        double lonDelta = 2_500.0 / (111_320.0 * Math.max(0.1, Math.cos(Math.toRadians(lat))));
        List<SpatialFeature> candidates = featureRepository.findInBoundingBox(
                null, lon - lonDelta, lat - latDelta, lon + lonDelta, lat + latDelta);

        SpatialFeature nearest = null;
        double minMeters = Double.MAX_VALUE;
        for (SpatialFeature f : candidates) {
            double d = transformService.haversineMeters(lon, lat, f.getLongitude(), f.getLatitude());
            if (d < minMeters) {
                minMeters = d;
                nearest = f;
            }
        }

        if (nearest == null || minMeters > 2500) {
            return ResponseEntity.ok(Map.of("type", "FeatureCollection", "features", List.of()));
        }
        return ResponseEntity.ok(Map.of(
                "type", "FeatureCollection",
                "features", List.of(Map.of(
                        "type", "Feature",
                        "id", nearest.getId(),
                        "properties", Map.of(
                                "name", nearest.getName(),
                                "layerCode", nearest.getLayerCode(),
                                "category", nearest.getCategory(),
                                "distanceMeters", Math.round(minMeters * 10.0) / 10.0
                        )
                ))
        ));
    }

    private void drawTwinZoneOverlay(Graphics2D g, int width, int height,
                                     double minLon, double maxLat, double spanLon, double spanLat) {
        int x1 = (int) Math.round(((126.971 - minLon) / spanLon) * width);
        int y1 = (int) Math.round(((maxLat - 37.572) / spanLat) * height);
        int x2 = (int) Math.round(((126.985 - minLon) / spanLon) * width);
        int y2 = (int) Math.round(((maxLat - 37.561) / spanLat) * height);

        int rx = Math.min(x1, x2), ry = Math.min(y1, y2);
        int rw = Math.abs(x2 - x1), rh = Math.abs(y2 - y1);
        if (rw > 4 && rh > 4) {
            g.setColor(new Color(56, 189, 248, 36));
            g.fillRect(rx, ry, rw, rh);
            g.setColor(new Color(56, 189, 248, 180));
            g.setStroke(new BasicStroke(1.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 0, new float[]{6f, 4f}, 0));
            g.drawRect(rx, ry, rw, rh);
            g.setFont(new Font("SansSerif", Font.BOLD, 11));
            g.drawString("3D TWIN SENSOR ZONE (WMS)", rx + 6, ry + 15);
        }
    }

    private double[] parseBboxToWgs84(String bboxStr, String normalizedCrs) {
        String[] parts = bboxStr.split(",");
        if (parts.length != 4) {
            throw new IllegalArgumentException("Invalid BBOX: " + bboxStr);
        }
        double minX = Double.parseDouble(parts[0].trim());
        double minY = Double.parseDouble(parts[1].trim());
        double maxX = Double.parseDouble(parts[2].trim());
        double maxY = Double.parseDouble(parts[3].trim());

        var p1 = transformService.transform(minX, minY, normalizedCrs, "EPSG:4326");
        var p2 = transformService.transform(maxX, maxY, normalizedCrs, "EPSG:4326");
        return new double[]{
                Math.min(p1.x(), p2.x()),
                Math.min(p1.y(), p2.y()),
                Math.max(p1.x(), p2.x()),
                Math.max(p1.y(), p2.y())
        };
    }

    private String extractLayerFilter(String layers) {
        if (layers == null || layers.isBlank() || layers.contains("spatial_features")) {
            return null;
        }
        String clean = layers.contains(":") ? layers.substring(layers.indexOf(':') + 1) : layers;
        return clean.trim().toUpperCase();
    }

    private Color colorForLayer(String layerCode) {
        return switch (layerCode == null ? "" : layerCode) {
            case "SENSOR" -> new Color(239, 68, 68);
            case "PARK" -> new Color(52, 211, 153);
            case "TRANSIT" -> new Color(251, 191, 36);
            default -> new Color(56, 189, 248);
        };
    }

    private String getParam(Map<String, String> params, String key, String defaultValue) {
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(key) && entry.getValue() != null && !entry.getValue().isBlank()) {
                return entry.getValue();
            }
        }
        return defaultValue;
    }

    private int parseInt(String val, int fallback) {
        try { return Integer.parseInt(val.trim()); } catch (Exception e) { return fallback; }
    }

    private int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(v, max));
    }
}
