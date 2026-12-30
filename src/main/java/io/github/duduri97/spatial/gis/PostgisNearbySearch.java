package io.github.duduri97.spatial.gis;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * Walks the GiST index outwards from the point and stops after `limit` rows (KNN, the {@code <->} operator).
 * Distances are on geography: in EPSG:3857 metres they would come out 26% too long at Seoul.
 */
@Repository
@Profile("postgis")
public class PostgisNearbySearch implements NearbySearch {

    /** Must stay the same text as idx_spatial_geog in postgis/schema.sql, or the index is not used. */
    static final String POSITION = "geography(ST_SetSRID(ST_MakePoint(f.longitude, f.latitude), 4326))";

    private static final String HERE = "geography(ST_SetSRID(ST_MakePoint(:lon, :lat), 4326))";

    /** false: on a sphere, like the haversine formula that the other profiles use. */
    private static final String NEAREST = """
            SELECT * FROM (
                SELECT %1$s, ST_Distance(%2$s, %3$s, false) AS meters
                FROM spatial_features f
                %4$s
                ORDER BY %2$s <-> %3$s
                LIMIT :limit
            ) d
            WHERE meters <= :radius ORDER BY meters, id
            """;

    /**
     * The radius is checked after the limit: the nearest rows are the same either way. With ST_DWithin inside, PostgreSQL
     * expects few rows, and may collect and sort everything in the circle instead of walking the index.
     */
    static final String ANY_LAYER = NEAREST.formatted(FeatureRow.COLUMNS, POSITION, HERE, "");

    /** Here ST_DWithin stays: a layer may have nothing nearby, and the walk must not go on through the whole country. */
    private static final String ONE_LAYER = NEAREST.formatted(FeatureRow.COLUMNS, POSITION, HERE,
            "WHERE f.layer_code = :layer AND ST_DWithin(" + POSITION + ", " + HERE + ", :radius, false)");

    private final JdbcClient jdbc;

    public PostgisNearbySearch(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<Found> nearest(double lon, double lat, double radiusMeters, String layer, int limit) {
        var query = jdbc.sql(layer == null ? ANY_LAYER : ONE_LAYER)
                .param("lon", lon).param("lat", lat).param("radius", radiusMeters).param("limit", limit);
        return (layer == null ? query : query.param("layer", layer))
                .query((rs, i) -> new Found(FeatureRow.read(rs, i), rs.getDouble("meters")))
                .list();
    }
}
