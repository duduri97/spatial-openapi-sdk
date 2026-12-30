package io.github.duduri97.spatial.gis;

import org.locationtech.jts.algorithm.locate.IndexedPointInAreaLocator;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.Location;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * For databases without PostGIS (H2, plain PostgreSQL): reads the positions in the box around the polygon
 * and looks at each one here.
 */
public class PlainFeaturesWithin implements FeaturesWithin {

    private static final String IN_BOX = """
            SELECT f.id, f.layer_code, f.longitude, f.latitude FROM spatial_features f
            WHERE f.longitude BETWEEN :minLon AND :maxLon AND f.latitude BETWEEN :minLat AND :maxLat
              AND (CAST(:layer AS varchar) IS NULL OR f.layer_code = CAST(:layer AS varchar))
            ORDER BY f.id LIMIT :most
            """;

    private final JdbcClient jdbc;
    private final int maxRowsRead;

    public PlainFeaturesWithin(JdbcOperations jdbc, int maxRowsRead) {
        this.jdbc = JdbcClient.create(jdbc);
        this.maxRowsRead = maxRowsRead;
    }

    @Override
    public Found find(Geometry polygon, String layer, int limit) {
        Envelope box = polygon.getEnvelopeInternal();
        IndexedPointInAreaLocator area = new IndexedPointInAreaLocator(polygon);
        TreeMap<String, Long> countByLayer = new TreeMap<>();
        List<Long> first = new ArrayList<>();
        int[] read = {0};
        jdbc.sql(IN_BOX)
                .param("minLon", box.getMinX()).param("maxLon", box.getMaxX())
                .param("minLat", box.getMinY()).param("maxLat", box.getMaxY())
                .param("layer", layer).param("most", maxRowsRead + 1L)
                .query(rs -> {
                    if (++read[0] > maxRowsRead) {
                        throw new IllegalArgumentException("More than " + maxRowsRead
                                + " features around this area. Use a smaller area, or the postgis profile.");
                    }
                    Coordinate position = new Coordinate(rs.getDouble("longitude"), rs.getDouble("latitude"));
                    if (area.locate(position) != Location.EXTERIOR) {
                        countByLayer.merge(rs.getString("layer_code"), 1L, Long::sum);
                        if (first.size() < limit) {
                            first.add(rs.getLong("id"));
                        }
                    }
                });
        List<FeatureRow> rows = first.isEmpty() ? List.of()
                : jdbc.sql("SELECT " + FeatureRow.COLUMNS + " FROM spatial_features f WHERE f.id IN (:ids) ORDER BY f.id")
                        .param("ids", first).query(FeatureRow::read).list();
        return new Found(countByLayer, rows);
    }
}
