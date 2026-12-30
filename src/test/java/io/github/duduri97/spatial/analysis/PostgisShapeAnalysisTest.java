package io.github.duduri97.spatial.analysis;

import io.github.duduri97.spatial.gis.CoordinateTransformService;
import io.github.duduri97.spatial.gis.FeaturesWithin;
import io.github.duduri97.spatial.gis.PlainFeaturesWithin;
import io.github.duduri97.spatial.gis.PostgisFeaturesWithin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.locationtech.jts.geom.Geometry;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionOperations;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/** The same tests against PostGIS, and the same shapes measured by PostGIS. Runs only where POSTGIS_TEST=true (CI). */
@ActiveProfiles("postgis")
@EnabledIfEnvironmentVariable(named = "POSTGIS_TEST", matches = "true")
class PostgisShapeAnalysisTest extends ShapeAnalysisApiTest {

    private final ShapeCalculator calculator = new ShapeCalculator(new CoordinateTransformService());

    @Autowired
    private TransactionOperations transaction;

    @Test
    void allWaysOfSearchingAgree() {
        assertThat(featuresWithin).isInstanceOf(PostgisFeaturesWithin.class);
        List<FeaturesWithin> ways = List.of(new PlainFeaturesWithin(jdbc, 200_000), new PostgisFeaturesWithin(jdbc, transaction, Double.POSITIVE_INFINITY), new PostgisFeaturesWithin(jdbc, transaction, 0));
        SHAPES.forEach((name, geoJson) -> {
            for (String layer : new String[]{LAYER, null}) {
                List<FeaturesWithin.Found> found = ways.stream().map(way -> way.find(read(geoJson), layer, 500)).toList();
                assertThat(found.get(1)).as("whole: %s", name).isEqualTo(found.get(0));
                assertThat(found.get(2)).as("pieces: %s", name).isEqualTo(found.get(0));
            }
        });
    }

    /** ST_Segmentize adds a point every 0.001 degrees: PostGIS would otherwise bend long edges along the globe. */
    @Test
    void areasAndLengthsAgreeWithPostgis() {
        SHAPES.forEach((name, geoJson) -> {
            ShapeCalculator.Measured here = calculator.measure(read(geoJson));
            String geography = "geography(ST_Segmentize(ST_GeomFromGeoJSON(?), 0.001))";
            double area = jdbc.queryForObject("SELECT ST_Area(" + geography + ")", Double.class, geoJson);
            double length = jdbc.queryForObject("SELECT ST_Perimeter(" + geography + ")", Double.class, geoJson);
            assertThat(here.areaSqm()).as("area: %s", name).isCloseTo(area, within(area * 1e-5));
            assertThat(here.lengthMeters()).as("length: %s", name).isCloseTo(length, within(length * 1e-5));
        });
    }

    @Test
    void overlaysAndBuffersAgreeWithPostgis() {
        Geometry a = read(SHAPES.get("with a hole"));
        Geometry b = read(SHAPES.get("slanted"));
        double overlap = jdbc.queryForObject("SELECT ST_Area(geography(ST_Segmentize(ST_Intersection(ST_GeomFromGeoJSON(?), ST_GeomFromGeoJSON(?)), 0.001)))",
                Double.class, SHAPES.get("with a hole"), SHAPES.get("slanted"));
        assertThat(calculator.measureResult(calculator.overlay(a, b).intersection()).areaSqm()).isCloseTo(overlap, within(overlap * 1e-5));

        // ST_Buffer on geography works in UTM, whose scale here is off by up to 0.04%.
        double wider = jdbc.queryForObject("SELECT ST_Area(ST_Buffer(geography(ST_GeomFromGeoJSON(?)), 100, 16))", Double.class, NORTH_ZONE);
        assertThat(calculator.measureResult(calculator.buffer(read(NORTH_ZONE), 100)).areaSqm()).isCloseTo(wider, within(wider * 1e-3));
    }

    @Test
    void aSlowQueryIsStopped() {
        JdbcTemplate impatient = new JdbcTemplate(jdbc.getDataSource());
        impatient.setQueryTimeout(1);
        assertThatThrownBy(() -> impatient.queryForObject("SELECT 1 FROM pg_sleep(5)", Integer.class)).isInstanceOf(QueryTimeoutException.class);
    }

    private Geometry read(String geoJson) {
        return GeoJsonShapes.read(json.readTree(geoJson), "geometry");
    }
}
