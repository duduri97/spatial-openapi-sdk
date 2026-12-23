package io.github.duduri97.spatial.gis;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Connection;

/** Vector tiles built inside PostGIS. Active only with the "postgis" profile. */
@Repository
@Profile("postgis")
public class PostgisTileRepository {

    /** Up to this zoom a tile shows counts per grid cell; above it, the features themselves. */
    public static final int OVERVIEW_MAX_ZOOM = 12;

    /** Same 8% margin as /tiles/v1, so symbols on a tile edge are not cut. 328 / 4096 = 8%. */
    private static final String FEATURE_TILE = """
            WITH mvt AS (
                SELECT f.id, f.name, f.layer_code AS "layerCode", f.category, f.elevation,
                       ST_AsMVTGeom(f.geom, ST_TileEnvelope(?, ?, ?), 4096, 328, true) AS geom
                FROM spatial_features f
                WHERE f.geom && ST_TileEnvelope(?, ?, ?, margin => 0.08)
                  AND (CAST(? AS varchar) IS NULL OR f.layer_code = CAST(? AS varchar))
            )
            SELECT ST_AsMVT(mvt.*, 'spatial_features', 4096, 'geom', 'id') AS tile, count(*) AS features
            FROM mvt WHERE geom IS NOT NULL
            """;

    /** Three cells (9%) of the neighbouring tiles are included as the margin. */
    private static final String OVERVIEW_TILE = """
            WITH cells AS (
                SELECT gx, gy, sum(n) AS n
                FROM spatial_feature_overview
                WHERE z = ? AND tx BETWEEN ? - 1 AND ? + 1 AND ty BETWEEN ? - 1 AND ? + 1
                  AND gx BETWEEN ? * 32 - 3 AND ? * 32 + 34
                  AND gy BETWEEN ? * 32 - 3 AND ? * 32 + 34
                  AND (CAST(? AS varchar) IS NULL OR layer_code = CAST(? AS varchar))
                GROUP BY gx, gy
            ), mvt AS (
                SELECT n::bigint AS count,
                       ST_MakePoint((gx - ? * 32) * 128 + 64, (gy - ? * 32) * 128 + 64) AS geom
                FROM cells
            )
            SELECT ST_AsMVT(mvt.*, 'spatial_features_overview', 4096, 'geom') AS tile, count(*) AS features
            FROM mvt
            """;

    public record Tile(byte[] bytes, long featureCount) {
    }

    private final JdbcTemplate jdbc;

    public PostgisTileRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** After the tables exist and the sample features are in. */
    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void prepare() {
        run("postgis/schema.sql");
        Boolean empty = jdbc.queryForObject("SELECT NOT EXISTS (SELECT 1 FROM spatial_feature_overview)", Boolean.class);
        if (Boolean.TRUE.equals(empty)) {
            run("postgis/refresh-overview.sql");
        }
    }

    /** New or moved features show at zoom 0-12 only after this. */
    @Transactional
    public void refreshOverview() {
        run("postgis/refresh-overview.sql");
    }

    public Tile tile(int z, int x, int y, String layer) {
        Object[] args = z <= OVERVIEW_MAX_ZOOM
                ? new Object[]{z, x, x, y, y, x, x, y, y, layer, layer, x, y}
                : new Object[]{z, x, y, z, x, y, layer, layer};
        return jdbc.queryForObject(z <= OVERVIEW_MAX_ZOOM ? OVERVIEW_TILE : FEATURE_TILE, (rs, i) -> {
            byte[] bytes = rs.getBytes("tile");
            return new Tile(bytes == null ? new byte[0] : bytes, rs.getLong("features"));
        }, args);
    }

    private void run(String script) {
        jdbc.execute((Connection c) -> {
            ScriptUtils.executeSqlScript(c, new ClassPathResource(script));
            return null;
        });
    }
}
