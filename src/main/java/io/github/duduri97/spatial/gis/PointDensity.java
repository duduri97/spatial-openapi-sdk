package io.github.duduri97.spatial.gis;

import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * How many features lie in each cell of a grid, for pictures and tiles with too many of them to show one by one.
 * Counts them in the table, or reads the counts that PostgisTileRepository keeps in spatial_feature_overview.
 * Both use the same grid. The kept counts are only as new as their last refresh.
 */
public class PointDensity {

    /** The square world of EPSG:3857, cut into 2^zoom tiles of 32 cells each way. Cell 0, 0 is in the north west. */
    public record Grid(int zoom) {

        static final int CELLS_PER_TILE = 32;
        static final int MAX_ZOOM = 24;

        int size() {
            return CELLS_PER_TILE << zoom;
        }

        int x(double lon) {
            return inside((lon + 180) / 360);
        }

        int y(double lat) {
            return inside((1 - Math.log(Math.tan(Math.PI / 4 + Math.toRadians(lat) / 2)) / Math.PI) / 2);
        }

        /** 0.5 gives the middle of cell 0. */
        double lon(double x) {
            return x / size() * 360 - 180;
        }

        double lat(double y) {
            return Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * y / size()))));
        }

        private int inside(double part) {
            return (int) Math.clamp(Math.floor(part * size()), 0, size() - 1);
        }
    }

    /** `layerCode` is the layer with the most features in the cell. */
    public record Cell(int x, int y, long count, String layerCode, long countOfLayer) {

        private Cell and(Cell other) {
            Cell more = other.countOfLayer > countOfLayer ? other : this;
            return new Cell(x, y, count + other.count, more.layerCode, more.countOfLayer);
        }
    }

    private static final String COUNT_NOW = """
            SELECT gx, gy, layer_code, count(*) AS n
            FROM (
                SELECT f.layer_code,
                       CAST(FLOOR((f.longitude + 180) / 360 * :size) AS integer) AS gx,
                       CAST(FLOOR((1 - LN(TAN(PI() / 4 + RADIANS(f.latitude) / 2)) / PI()) / 2 * :size) AS integer) AS gy
                FROM spatial_features f
                WHERE f.longitude BETWEEN :minLon AND :maxLon AND f.latitude BETWEEN :minLat AND :maxLat
                  AND (CAST(:layer AS varchar) IS NULL OR f.layer_code = CAST(:layer AS varchar))
            ) c
            WHERE gx BETWEEN :x1 AND :x2 AND gy BETWEEN :y1 AND :y2
            GROUP BY gx, gy, layer_code
            ORDER BY gx, gy, layer_code
            """;

    private static final String COUNTED_BEFORE = """
            SELECT gx, gy, layer_code, n
            FROM spatial_feature_overview
            WHERE z = :zoom AND tx BETWEEN :x1 / 32 AND :x2 / 32 AND ty BETWEEN :y1 / 32 AND :y2 / 32
              AND gx BETWEEN :x1 AND :x2 AND gy BETWEEN :y1 AND :y2
              AND (CAST(:layer AS varchar) IS NULL OR layer_code = CAST(:layer AS varchar))
            ORDER BY gx, gy, layer_code
            """;

    /** Cell borders are found again from their longitude and latitude; the cell numbers in the query have the last word. */
    private static final double ROUNDING_DEGREES = 1e-9;

    private final JdbcClient jdbc;
    private final int overviewMaxZoom;

    /** @param overviewMaxZoom use the kept counts up to this zoom; -1 if there are none */
    public PointDensity(JdbcOperations jdbc, int overviewMaxZoom) {
        this.jdbc = JdbcClient.create(jdbc);
        this.overviewMaxZoom = overviewMaxZoom;
    }

    /** Every cell that the box touches and that is not empty, counted as a whole. */
    public Collection<Cell> cells(Grid grid, FeatureFilter.Box box, String layer) {
        return cells(grid, grid.x(box.minLon()), grid.y(box.maxLat()), grid.x(box.maxLon()), grid.y(box.minLat()), layer);
    }

    /** From cell x1, y1 to cell x2, y2, both included. */
    public Collection<Cell> cells(Grid grid, int x1, int y1, int x2, int y2, String layer) {
        boolean counted = grid.zoom() <= overviewMaxZoom;
        JdbcClient.StatementSpec query = jdbc.sql(counted ? COUNTED_BEFORE : COUNT_NOW)
                .param("x1", x1).param("y1", y1).param("x2", x2).param("y2", y2).param("layer", layer);
        query = counted ? query.param("zoom", grid.zoom()) : query.param("size", grid.size())
                .param("minLon", grid.lon(x1) - ROUNDING_DEGREES).param("maxLon", grid.lon(x2 + 1.0) + ROUNDING_DEGREES)
                .param("minLat", grid.lat(y2 + 1.0) - ROUNDING_DEGREES).param("maxLat", grid.lat(y1) + ROUNDING_DEGREES);
        Map<Long, Cell> cells = new LinkedHashMap<>();
        query.query(rs -> {
            int x = rs.getInt("gx");
            int y = rs.getInt("gy");
            long n = rs.getLong("n");
            cells.merge((long) x << 32 | y, new Cell(x, y, n, rs.getString("layer_code"), n), Cell::and);
        });
        return cells.values();
    }
}
