package io.github.duduri97.spatial.gis;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * For databases without PostGIS (H2, plain PostgreSQL). The box can use the (longitude, latitude) index,
 * but the distance of everything in the box is calculated before the nearest are known.
 * The box does not reach across the 180th meridian.
 */
@Repository
@Profile("!postgis")
public class PlainSqlNearbySearch implements NearbySearch {

    private static final double METERS_PER_DEGREE = 111_000.0;

    /** Haversine, with the same earth radius as CoordinateTransformService. */
    private static final String NEAREST = """
            SELECT * FROM (
                SELECT %s,
                       2 * 6371000.0 * ASIN(SQRT(LEAST(1.0,
                           POWER(SIN(RADIANS(f.latitude - :lat) / 2), 2)
                           + COS(RADIANS(:lat)) * COS(RADIANS(f.latitude)) * POWER(SIN(RADIANS(f.longitude - :lon) / 2), 2)))) AS meters
                FROM spatial_features f
                WHERE f.longitude BETWEEN :lon - :lonDelta AND :lon + :lonDelta
                  AND f.latitude BETWEEN :lat - :latDelta AND :lat + :latDelta
                  AND (CAST(:layer AS varchar) IS NULL OR f.layer_code = CAST(:layer AS varchar))
            ) d
            WHERE meters <= :radius ORDER BY meters, id LIMIT :limit
            """.formatted(FeatureRow.COLUMNS);

    private final JdbcClient jdbc;

    public PlainSqlNearbySearch(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<Found> nearest(double lon, double lat, double radiusMeters, String layer, int limit) {
        double latDelta = radiusMeters / METERS_PER_DEGREE;
        // Meridians come closer towards the poles, so the far edge of the circle decides the width.
        double edge = Math.min(89.0, Math.abs(lat) + latDelta);
        return jdbc.sql(NEAREST)
                .param("lon", lon).param("lat", lat)
                .param("lonDelta", latDelta / Math.cos(Math.toRadians(edge))).param("latDelta", latDelta)
                .param("layer", layer).param("radius", radiusMeters).param("limit", limit)
                .query((rs, i) -> new Found(FeatureRow.read(rs, i), rs.getDouble("meters")))
                .list();
    }
}
