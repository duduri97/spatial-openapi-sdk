package io.github.duduri97.spatial.gis;

import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.io.WKBWriter;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionOperations;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * Lets PostGIS decide. The GiST index on geom (EPSG:3857) finds the candidates; the decision itself is made in
 * longitude and latitude, where the edges of the polygon are straight.
 */
public class PostgisFeaturesWithin implements FeaturesWithin {

    /** The index box is a millimetre wider, so that rounding in the projection cannot lose a point on the edge. */
    private static final String IN_BOX = "f.geom && ST_Expand(ST_Transform(%s, 3857), 0.001)";
    private static final String INSIDE = "ST_Intersects(area.g, ST_SetSRID(ST_MakePoint(f.longitude, f.latitude), 4326))";
    private static final String IN_LAYER = "(CAST(:layer AS varchar) IS NULL OR f.layer_code = CAST(:layer AS varchar))";

    private static final String WHOLE = """
            WITH area AS MATERIALIZED (SELECT ST_GeomFromWKB(:polygon, 4326) AS g),
            hit AS MATERIALIZED (
                SELECT f.id, f.layer_code FROM area CROSS JOIN spatial_features f WHERE %s AND %s AND %s
            )
            """.formatted(IN_BOX.formatted("ST_MakeEnvelope(:minLon, :minLat, :maxLon, :maxLat, 4326)"), INSIDE, IN_LAYER);

    /**
     * ST_Subdivide cuts where there are too many corners, and a long diagonal has only a few. ST_Segmentize adds some,
     * so that it is cut as well. Each piece asks the index for its own small box.
     * A point on a cut belongs to two pieces, hence DISTINCT.
     */
    private static final String PIECES = """
            WITH area AS MATERIALIZED (SELECT ST_Subdivide(ST_Segmentize(ST_GeomFromWKB(:polygon, 4326), :edge), 128) AS g),
            hit AS MATERIALIZED (
                SELECT DISTINCT f.id, f.layer_code FROM area JOIN spatial_features f ON %s AND %s WHERE %s
            )
            """.formatted(IN_BOX.formatted("ST_Envelope(area.g)"), INSIDE, IN_LAYER);

    /** The counts and the first rows in one statement: the polygon is compared with the points only once. */
    private static final String ANSWER = """
            SELECT 0 AS part, h.layer_code, count(*) AS n, CAST(NULL AS bigint) AS id, CAST(NULL AS varchar) AS name,
                   CAST(NULL AS varchar) AS category, CAST(NULL AS double precision) AS longitude, CAST(NULL AS double precision) AS latitude,
                   CAST(NULL AS double precision) AS elevation, CAST(NULL AS varchar) AS description
            FROM hit h GROUP BY h.layer_code
            UNION ALL
            SELECT 1, f.layer_code, 0, f.id, f.name, f.category, f.longitude, f.latitude, f.elevation, f.description
            FROM (SELECT id FROM hit ORDER BY id LIMIT :limit) first JOIN spatial_features f ON f.id = first.id
            ORDER BY part, id
            """;

    /** Enough to cut a long diagonal into 16 pieces, without cutting a shape finer that has many corners anyway. */
    private static final int EDGES_ADDED = 1024;

    private final JdbcClient jdbc;
    private final TransactionOperations transaction;
    private final double piecesFrom;

    /** @param piecesFrom the size of the box around a polygon, in square degrees, from which it is cut into pieces */
    public PostgisFeaturesWithin(JdbcOperations jdbc, TransactionOperations transaction, double piecesFrom) {
        this.jdbc = JdbcClient.create(jdbc);
        this.transaction = transaction;
        this.piecesFrom = piecesFrom;
    }

    @Override
    public Found find(Geometry polygon, String layer, int limit) {
        TreeMap<String, Long> countByLayer = new TreeMap<>();
        List<FeatureRow> first = new ArrayList<>();
        Envelope box = polygon.getEnvelopeInternal();
        boolean inPieces = box.getArea() >= piecesFrom;
        var query = jdbc.sql((inPieces ? PIECES : WHOLE) + ANSWER)
                .param("polygon", new WKBWriter().write(polygon)).param("layer", layer).param("limit", limit);
        if (inPieces) {
            query = query.param("edge", polygon.getLength() / EDGES_ADDED);
        } else {
            query = query.param("minLon", box.getMinX()).param("maxLon", box.getMaxX())
                    .param("minLat", box.getMinY()).param("maxLat", box.getMaxY());
        }
        var ready = query;
        transaction.executeWithoutResult(status -> {
            // PostgreSQL cannot guess how many points are inside, guesses high, and compiles the query for over 100 ms.
            jdbc.sql("SET LOCAL jit = off").update();
            ready.query(rs -> {
                if (rs.getInt("part") == 0) {
                    countByLayer.put(rs.getString("layer_code"), rs.getLong("n"));
                } else {
                    first.add(FeatureRow.read(rs, first.size()));
                }
            });
        });
        return new Found(countByLayer, first);
    }
}
