package io.github.duduri97.spatial.gis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** The same tests against PostGIS, and what only PostGIS can answer. Runs only where POSTGIS_TEST=true (CI). */
@ActiveProfiles("postgis")
@EnabledIfEnvironmentVariable(named = "POSTGIS_TEST", matches = "true")
class PostgisFeatureQueryTest extends FeatureQueryTest {

    /** City Hall in Seoul, Busan, Jeju, and the islands furthest from the central meridians. */
    private static final double[][] PLACES = {
            {126.9780, 37.5665}, {129.0756, 35.1796}, {126.5312, 33.4996}, {124.7100, 37.9600}, {130.9057, 37.4845}, {131.8695, 37.2426}};

    @Autowired
    private JdbcTemplate database;
    @Autowired
    private JdbcClient named;
    @Autowired
    private TransactionTemplate transaction;
    @Autowired
    private NearbySearch search;
    @Autowired
    private CoordinateTransformService service;

    @Test
    void nearbyCanWalkTheGeographyIndex() {
        assertThat(search).isInstanceOf(PostgisNearbySearch.class);
        List<String> plan = transaction.execute(status -> {
            named.sql("SET LOCAL enable_seqscan = off").update();
            return named.sql("EXPLAIN " + PostgisNearbySearch.ANY_LAYER)
                    .param("lon", 127.0).param("lat", 37.5).param("radius", 3000.0).param("limit", 5)
                    .query(String.class).list();
        });
        assertThat(String.join("\n", plan)).contains("Index Scan using idx_spatial_geog", "Order By");
    }

    @Test
    void coordinatesAgreeWithPostgis() {
        for (String crs : List.of("3857", "5179", "5186")) {
            for (double[] place : PLACES) {
                double[] postgis = database.queryForObject("""
                        SELECT ST_X(p), ST_Y(p) FROM ST_Transform(ST_SetSRID(ST_MakePoint(?, ?), 4326), CAST(? AS integer)) p
                        """, (rs, i) -> new double[]{rs.getDouble(1), rs.getDouble(2)}, place[0], place[1], crs);
                var there = service.transform(place[0], place[1], "4326", crs);
                assertThat(there.x()).as("x %s %s", crs, place[0]).isCloseTo(postgis[0], within(0.01));
                assertThat(there.y()).as("y %s %s", crs, place[0]).isCloseTo(postgis[1], within(0.01));
                var back = service.transform(postgis[0], postgis[1], crs, "4326");
                assertThat(back.x()).as("lon %s %s", crs, place[0]).isCloseTo(place[0], within(1.2e-7));
                assertThat(back.y()).as("lat %s %s", crs, place[0]).isCloseTo(place[1], within(1e-7));
            }
        }
    }
}
