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

    /** false: on a sphere, like the haversine formula that the other profiles use. */
    private static final String NEAREST = """
            SELECT * FROM (
                SELECT %1$s, ST_Distance(%2$s, geography(ST_SetSRID(ST_MakePoint(:lon, :lat), 4326)), false) AS meters
                FROM spatial_features f
                WHERE ST_DWithin(%2$s, geography(ST_SetSRID(ST_MakePoint(:lon, :lat), 4326)), :radius, false)%3$s
                ORDER BY %2$s <-> geography(ST_SetSRID(ST_MakePoint(:lon, :lat), 4326))
                LIMIT :limit
            ) d
            ORDER BY meters, id
            """;
    private static final String ANY_LAYER = NEAREST.formatted(FeatureRow.COLUMNS, POSITION, "");
    private static final String ONE_LAYER = NEAREST.formatted(FeatureRow.COLUMNS, POSITION, " AND f.layer_code = :layer");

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
