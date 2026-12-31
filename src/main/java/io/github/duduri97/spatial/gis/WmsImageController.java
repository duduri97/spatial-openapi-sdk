package io.github.duduri97.spatial.gis;

import io.github.duduri97.spatial.common.WorkGate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Built-in OGC WMS 1.1.1 / 1.3.0 compatible 2D raster map endpoint (/geoserver/spatial/wms)
 * with revision-aware ETag (304 Not Modified), bounded LRU tile cache, EPSG:4326/3857/5179/5186 support,
 * and GetFeatureInfo for the symbol under a pixel. MapPictureRenderer draws the pictures.
 */
@RestController
@RequestMapping("/geoserver/spatial/wms")
public class WmsImageController {

    private static final String ALL_FEATURES = "spatial:spatial_features";

    /** Nobody needs an API key here, and a picture takes up to 16 MB while it is drawn. */
    private static final int MAX_DRAWING = 4;
    private static final int MAX_WAITING = 50;
    private static final long MAX_WAIT_MILLIS = 10_000;

    /** On a map of the whole world, a symbol covers hundreds of kilometres. */
    private static final double MAX_CLICK_METERS = 50_000;

    private final MapPictureRenderer renderer;
    private final NearbySearch nearbySearch;
    private final CoordinateTransformService transformService;
    private final WmsTileCacheService tileCacheService;
    private final WorkGate drawing = new WorkGate("MAP_BUSY", MAX_DRAWING, MAX_WAITING, MAX_WAIT_MILLIS);

    public WmsImageController(
            MapPictureRenderer renderer,
            NearbySearch nearbySearch,
            CoordinateTransformService transformService,
            WmsTileCacheService tileCacheService) {
        this.renderer = renderer;
        this.nearbySearch = nearbySearch;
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
        MapView view = viewOf(params, width, height);
        boolean transparent = "true".equalsIgnoreCase(getParam(params, "TRANSPARENT", "true"));

        String layerFilter = layerOf(getParam(params, "LAYERS", ALL_FEATURES));
        long epoch = tileCacheService.currentEpochForLayer(layerFilter);
        String cacheKey = tileCacheService.buildCacheKey(epoch, view.key(), layerFilter, transparent);
        String etag = tileCacheService.computeEtag(epoch, cacheKey);

        WmsTileCacheService.CachedTile cached = tileCacheService.getIfFresh(cacheKey);
        if (cached != null && ifNoneMatch != null && ifNoneMatch.equals(cached.etag())) {
            tileCacheService.recordNotModified();
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                    .header(HttpHeaders.ETAG, cached.etag())
                    .header("X-Tile-Cache", "HIT")
                    .build();
        }

        WmsTileCacheService.TileResolution resolution = tileCacheService.getOrRenderSingleflight(
                epoch,
                layerFilter,
                cacheKey,
                etag,
                () -> drawing.run(() -> renderer.render(view, layerFilter, transparent))
        );

        ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                .header(HttpHeaders.ETAG, resolution.tile().etag())
                .header(HttpHeaders.CACHE_CONTROL, "public, max-age=60, stale-if-error=300")
                .header("X-Tile-Cache", resolution.cacheHeader());
        if ("STALE_IF_ERROR".equals(resolution.cacheHeader())) {
            builder.header("Warning", "111 - \"Revalidation Failed: serving stale-if-error tile\"");
        }
        return builder.contentType(MediaType.IMAGE_PNG).body(resolution.tile().pngBytes());
    }

    /** The nearest feature of the asked layer whose symbol is under the clicked pixel. */
    private ResponseEntity<Map<String, Object>> handleGetFeatureInfo(Map<String, String> params) {
        int width = clamp(parseInt(getParam(params, "WIDTH", "512"), 512), 1, 4096);
        int height = clamp(parseInt(getParam(params, "HEIGHT", "512"), 512), 1, 4096);
        int x = parseInt(getParam(params, "I", getParam(params, "X", "256")), 256);
        int y = parseInt(getParam(params, "J", getParam(params, "Y", "256")), 256);
        MapView view = viewOf(params, width, height);
        String layer = layerOf(getParam(params, "QUERY_LAYERS", getParam(params, "LAYERS", ALL_FEATURES)));

        List<Map<String, Object>> found = view.toLonLat(x, y).stream()
                .flatMap(at -> nearbySearch.nearest(at[0], at[1],
                        Math.min(MAX_CLICK_METERS, view.groundMeters(x, y, MapPictureRenderer.HALO_RADIUS)), layer, 1).stream())
                .map(WmsImageController::describe)
                .toList();
        return ResponseEntity.ok(Map.of("type", "FeatureCollection", "features", found));
    }

    private static Map<String, Object> describe(NearbySearch.Found found) {
        FeatureRow feature = found.feature();
        return Map.of(
                "type", "Feature",
                "id", feature.id(),
                "properties", Map.of(
                        "name", feature.name(),
                        "layerCode", feature.layerCode(),
                        "category", feature.category(),
                        "distanceMeters", Math.round(found.meters() * 10.0) / 10.0
                )
        );
    }

    private MapView viewOf(Map<String, String> params, int width, int height) {
        return MapView.of(transformService, width, height,
                getParam(params, "CRS", getParam(params, "SRS", "EPSG:3857")),
                getParam(params, "BBOX", "14120000,4505000,14155000,4530000"));
    }

    /** Null for every layer, however that was written: the cache keeps one picture for all of them. */
    private static String layerOf(String layers) {
        String only = null;
        for (String name : layers.split(",")) {
            String layer = name.toLowerCase(Locale.ROOT).contains("spatial_features") ? null
                    : new FeatureFilter(name.substring(name.indexOf(':') + 1), null).layer();
            if (layer == null) {
                return null;
            }
            if (only != null && !only.equals(layer)) {
                throw new IllegalArgumentException("Ask for one layer, or for all of them with spatial:spatial_features");
            }
            only = layer;
        }
        return only;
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
