package io.github.duduri97.spatial.gis;

import io.github.duduri97.spatial.common.WorkGate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Mapbox Vector Tiles (MVT v2.1 .pbf) tile endpoint & WMS PNG vs MVT bandwidth benchmark controller.
 * Serves both point facilities (spatial_features) and subsurface utility corridors (subsurface_corridors)
 * in a compact binary Protobuf payload (~85-95% smaller than 512x512 raster WMS PNGs).
 */
@RestController
public class MvtVectorTileController {

    public static final MediaType MVT_MEDIA_TYPE = MediaType.parseMediaType("application/vnd.mapbox-vector-tile");

    private static final int MARGIN_CELLS = 3;
    /** Nobody needs an API key here, and a tile holds up to 20,000 features in memory while it is built. */
    private static final int MAX_WAITING = 50;
    private static final long MAX_WAIT_MILLIS = 10_000;

    private final FeatureReader featureReader;
    private final PointDensity density;
    private final SubsurfaceCorridorService subsurfaceCorridorService;
    private final WmsImageController wmsImageController;
    private final int maxFeatures;
    private final WorkGate building;
    private final AtomicLong mvtTilesServed = new AtomicLong();

    public MvtVectorTileController(
            FeatureReader featureReader,
            PointDensity density,
            SubsurfaceCorridorService subsurfaceCorridorService,
            WmsImageController wmsImageController,
            @Value("${spatial.tiles.v1.max-features:20000}") int maxFeatures,
            @Value("${spatial.tiles.v1.max-concurrent:4}") int maxConcurrent) {
        this.building = new WorkGate("MAP_BUSY", maxConcurrent, MAX_WAITING, MAX_WAIT_MILLIS);
        this.featureReader = featureReader;
        this.density = density;
        this.maxFeatures = maxFeatures;
        this.subsurfaceCorridorService = subsurfaceCorridorService;
        this.wmsImageController = wmsImageController;
    }

    public long totalMvtTilesServed() {
        return mvtTilesServed.get();
    }

    @GetMapping("/tiles/v1/{z}/{x}/{y}.mvt")
    public ResponseEntity<byte[]> getVectorTile(
            @PathVariable int z,
            @PathVariable int x,
            @PathVariable int y,
            @RequestParam(required = false) String layer) {
        validateTileCoords(z, x, y);
        TileBuildResult built = building.run(() -> buildTile(z, x, y, layer));
        mvtTilesServed.incrementAndGet();

        String etag = "\"mvt-" + shortHash(built.bytes()) + "\"";
        return ResponseEntity.ok()
                .contentType(MVT_MEDIA_TYPE)
                .cacheControl(CacheControl.maxAge(Duration.ofSeconds(60)).cachePublic())
                .header(HttpHeaders.ETAG, etag)
                .header("X-Tile-Format", "MVT-2.1")
                .header("X-Feature-Count", String.valueOf(built.featureCount()))
                .header("X-Payload-Bytes", String.valueOf(built.bytes().length))
                .body(built.bytes());
    }

    @GetMapping("/api/v1/tiles/compare-bandwidth")
    public Map<String, Object> compareWmsVsMvtBandwidth(
            @RequestParam(defaultValue = "14") int z,
            @RequestParam(defaultValue = "13970") int x,
            @RequestParam(defaultValue = "6344") int y) throws IOException {
        validateTileCoords(z, x, y);
        MvtVectorTileEncoder.TileBounds bounds = MvtVectorTileEncoder.tileBoundsWgs84(z, x, y);

        AtomicLong mvtNanos = new AtomicLong();
        TileBuildResult mvt = building.run(() -> {
            long startedAt = System.nanoTime();
            TileBuildResult built = buildTile(z, x, y, null);
            mvtNanos.set(System.nanoTime() - startedAt);
            return built;
        });
        double mvtMs = Math.round((mvtNanos.get() / 1_000_000.0) * 100.0) / 100.0;

        String wgs84Bbox = String.format(java.util.Locale.ROOT, "%.6f,%.6f,%.6f,%.6f",
                bounds.minLon(), bounds.minLat(), bounds.maxLon(), bounds.maxLat());
        long wmsStart = System.nanoTime();
        ResponseEntity<?> wmsResp = wmsImageController.handleWms(Map.of(
                "SERVICE", "WMS",
                "REQUEST", "GetMap",
                "VERSION", "1.1.1",
                "CRS", "EPSG:4326",
                "BBOX", wgs84Bbox,
                "WIDTH", "512",
                "HEIGHT", "512",
                "LAYERS", "spatial:spatial_features",
                "TRANSPARENT", "true"
        ), null);
        double wmsMs = Math.round(((System.nanoTime() - wmsStart) / 1_000_000.0) * 100.0) / 100.0;

        byte[] wmsBytes = (wmsResp.getBody() instanceof byte[] b) ? b : new byte[0];
        int wmsLen = wmsBytes.length;
        int mvtLen = mvt.bytes().length;
        double savingsPct = wmsLen > 0
                ? Math.round(((wmsLen - mvtLen) * 10000.0) / wmsLen) / 100.0
                : 0.0;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tile", z + "/" + x + "/" + y);
        out.put("bboxWgs84", List.of(bounds.minLon(), bounds.minLat(), bounds.maxLon(), bounds.maxLat()));
        out.put("featureCount", mvt.featureCount());
        out.put("wmsPngBytes", wmsLen);
        out.put("mvtPbfBytes", mvtLen);
        out.put("bandwidthSavingsPercent", savingsPct);
        out.put("wmsRenderMs", wmsMs);
        out.put("mvtEncodeMs", mvtMs);
        out.put("mvtTileUrl", "/tiles/v1/" + z + "/" + x + "/" + y + ".mvt");
        return out;
    }

    private record TileBuildResult(byte[] bytes, int featureCount) {
    }

    private TileBuildResult buildTile(int z, int x, int y, String layerFilter) {
        MvtVectorTileEncoder.TileBounds bounds = MvtVectorTileEncoder.tileBoundsWgs84(z, x, y);
        double padLon = (bounds.maxLon() - bounds.minLon()) * 0.08;
        double padLat = (bounds.maxLat() - bounds.minLat()) * 0.08;

        String normalizedLayer = new FeatureFilter(layerFilter, null).layer();
        FeatureReader.Slice found = featureReader.upTo(new FeatureFilter(normalizedLayer, new FeatureFilter.Box(
                bounds.minLon() - padLon,
                bounds.minLat() - padLat,
                bounds.maxLon() + padLon,
                bounds.maxLat() + padLat
        )), maxFeatures);
        List<MvtVectorTileEncoder.MvtPointFeature> pointFeatures = found.more()
                ? cellsOf(z, x, y, normalizedLayer)
                : found.rows().stream().map(MvtVectorTileController::pointOf).toList();

        List<MvtVectorTileEncoder.MvtLineFeature> lineFeatures = new ArrayList<>();
        if (normalizedLayer == null || "SUBSURFACE".equals(normalizedLayer)) {
            long lineId = 10_000L;
            for (SubsurfaceCorridorService.UtilityCorridor corridor : subsurfaceCorridorService.listCorridors()) {
                boolean intersectsTile = corridor.waypoints().stream().anyMatch(w ->
                        w.lon() >= bounds.minLon() - padLon && w.lon() <= bounds.maxLon() + padLon
                                && w.lat() >= bounds.minLat() - padLat && w.lat() <= bounds.maxLat() + padLat);
                if (!intersectsTile) {
                    continue;
                }
                List<double[]> pts = corridor.waypoints().stream()
                        .map(w -> new double[]{w.lon(), w.lat()})
                        .toList();
                lineFeatures.add(new MvtVectorTileEncoder.MvtLineFeature(
                        ++lineId,
                        pts,
                        Map.of(
                                "corridorId", corridor.id(),
                                "utilityType", corridor.utilityType(),
                                "label", corridor.label(),
                                "diameterMm", corridor.diameterMm(),
                                "colorHex", corridor.colorHex()
                        )
                ));
            }
        }

        byte[] payload = MvtVectorTileEncoder.encodeTile(
                bounds,
                found.more() ? "spatial_features_overview" : "spatial_features",
                pointFeatures,
                "subsurface_corridors",
                lineFeatures
        );
        return new TileBuildResult(payload, pointFeatures.size() + lineFeatures.size());
    }

    private static MvtVectorTileEncoder.MvtPointFeature pointOf(FeatureRow f) {
        return new MvtVectorTileEncoder.MvtPointFeature(f.id(), f.longitude(), f.latitude(), Map.of(
                "name", f.name(),
                "layerCode", f.layerCode(),
                "category", f.category(),
                "elevation", f.elevation()
        ));
    }

    /** Counts per cell, as in the wide tiles of /tiles/v2: 32 x 32 cells and three more around them. */
    private List<MvtVectorTileEncoder.MvtPointFeature> cellsOf(int z, int x, int y, String layer) {
        PointDensity.Grid grid = new PointDensity.Grid(z);
        int cells = PointDensity.Grid.CELLS_PER_TILE;
        int last = grid.size() - 1;
        return density.cells(grid,
                        Math.max(0, x * cells - MARGIN_CELLS), Math.max(0, y * cells - MARGIN_CELLS),
                        Math.min(last, (x + 1) * cells - 1 + MARGIN_CELLS), Math.min(last, (y + 1) * cells - 1 + MARGIN_CELLS),
                        layer, maxFeatures + 1L).stream()
                .map(c -> new MvtVectorTileEncoder.MvtPointFeature(
                        0L, grid.lon(c.x() + 0.5), grid.lat(c.y() + 0.5), Map.of("count", c.count())))
                .toList();
    }

    static void validateTileCoords(int z, int x, int y) {
        if (z < 0 || z > 20) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Zoom z must be in [0, 20]");
        }
        int max = 1 << z;
        if (x < 0 || x >= max || y < 0 || y >= max) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Tile x/y out of bounds for zoom " + z);
        }
    }

    private static String shortHash(byte[] payload) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(payload.length > 0 ? payload : "empty".getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(dig, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
