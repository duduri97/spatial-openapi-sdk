package io.github.duduri97.spatial.gis;

import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * How many features lie in each cell of a grid, for pictures and tiles with too many of them to show one by one.
 * Counts them in the table, or reads the counts that PostgisTileRepository keeps in spatial_feature_overview.
 * Both use the same grid; a feature exactly on a border may go to either cell.
 * The kept counts are only as new as their last refresh.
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

    /**
     * %1$d is the size of the grid: as a bound value, the database could not tell that both expressions are the same.
     * One level on purpose. H2 keeps the whole result of an inner SELECT in memory, a row for every feature.
     */
    private static final String COUNT_NOW = """
            SELECT CAST(FLOOR((f.longitude + 180) / 360 * %1$d) AS integer) AS gx,
                   CAST(FLOOR((1 - LN(TAN(PI() / 4 + RADIANS(f.latitude) / 2)) / PI()) / 2 * %1$d) AS integer) AS gy,
                   f.layer_code, count(*) AS n
            FROM spatial_features f
            WHERE f.longitude BETWEEN :minLon AND :maxLon AND f.latitude BETWEEN :minLat AND :maxLat
              AND (CAST(:layer AS varchar) IS NULL OR f.layer_code = CAST(:layer AS varchar))
            GROUP BY CAST(FLOOR((f.longitude + 180) / 360 * %1$d) AS integer),
                     CAST(FLOOR((1 - LN(TAN(PI() / 4 + RADIANS(f.latitude) / 2)) / PI()) / 2 * %1$d) AS integer),
                     f.layer_code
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

    /** Cell borders are found again from their longitude and latitude, and may be off by a rounding error. */
    private static final double ROUNDING_DEGREES = 1e-9;

    private final JdbcClient jdbc;
    private final int overviewMaxZoom;

    /** @param overviewMaxZoom use the kept counts up to this zoom; -1 if there are none */
    public PointDensity(JdbcOperations jdbc, int overviewMaxZoom) {
        this.jdbc = JdbcClient.create(jdbc);
        this.overviewMaxZoom = overviewMaxZoom;
    }

    /**
     * Every cell that the box touches and that is not empty, counted as a whole.
     * @param atLeast how many features are known to be there. Kept counts below that are out of date and not used.
     */
    public Collection<Cell> cells(Grid grid, FeatureFilter.Box box, String layer, long atLeast) {
        return cells(grid, grid.x(box.minLon()), grid.y(box.maxLat()), grid.x(box.maxLon()), grid.y(box.minLat()), layer, atLeast);
    }

    /** From cell x1, y1 to cell x2, y2, both included. */
    public Collection<Cell> cells(Grid grid, int x1, int y1, int x2, int y2, String layerOrAll, long atLeast) {
        String layer = new FeatureFilter(layerOrAll, null).layer();
        if (grid.zoom() <= overviewMaxZoom) {
            Collection<Cell> kept = merged(jdbc.sql(COUNTED_BEFORE).param("zoom", grid.zoom())
                    .param("x1", x1).param("y1", y1).param("x2", x2).param("y2", y2).param("layer", layer));
            if (kept.stream().mapToLong(Cell::count).sum() >= atLeast) {
                return kept;
            }
        }
        Collection<Cell> counted = merged(jdbc.sql(COUNT_NOW.formatted(grid.size()))
                .param("minLon", grid.lon(x1) - ROUNDING_DEGREES).param("maxLon", grid.lon(x2 + 1.0) + ROUNDING_DEGREES)
                .param("minLat", grid.lat(y2 + 1.0) - ROUNDING_DEGREES).param("maxLat", grid.lat(y1) + ROUNDING_DEGREES)
                .param("layer", layer));
        counted.removeIf(cell -> cell.x() < x1 || cell.x() > x2 || cell.y() < y1 || cell.y() > y2);
        return counted;
    }

    private static Collection<Cell> merged(JdbcClient.StatementSpec query) {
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
