package io.github.duduri97.spatial.gis;

import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.Locale;

/** Same tiles as /tiles/v1, but found by a GiST index and encoded by PostGIS (ST_AsMVT). */
@RestController
@Profile("postgis")
public class PostgisTileController {

    private final PostgisTileRepository tiles;

    public PostgisTileController(PostgisTileRepository tiles) {
        this.tiles = tiles;
    }

    @GetMapping("/tiles/v2/{z}/{x}/{y}.mvt")
    public ResponseEntity<byte[]> tile(
            @PathVariable int z,
            @PathVariable int x,
            @PathVariable int y,
            @RequestParam(required = false) String layer) {
        MvtVectorTileController.validateTileCoords(z, x, y);
        String code = layer == null || layer.isBlank() ? null : layer.trim().toUpperCase(Locale.ROOT);
        PostgisTileRepository.Tile tile = tiles.tile(z, x, y, code);
        return ResponseEntity.ok()
                .contentType(MvtVectorTileController.MVT_MEDIA_TYPE)
                .cacheControl(CacheControl.maxAge(Duration.ofSeconds(60)).cachePublic())
                .header("X-Tile-Source", z <= PostgisTileRepository.OVERVIEW_MAX_ZOOM ? "overview" : "features")
                .header("X-Feature-Count", String.valueOf(tile.featureCount()))
                .body(tile.bytes());
    }
}
