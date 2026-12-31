package io.github.duduri97.spatial.gis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;

/** The same tests against PostGIS, where wide pictures read kept counts. Runs only where POSTGIS_TEST=true (CI). */
@ActiveProfiles("postgis")
@EnabledIfEnvironmentVariable(named = "POSTGIS_TEST", matches = "true")
class PostgisMapPictureTest extends MapPictureTest {

    @Autowired
    private PostgisTileRepository tiles;
    @Autowired
    private JdbcTemplate database;
    @Autowired
    private PointDensity density;

    @Override
    void afterSeed() {
        tiles.refreshOverview();
    }

    @Test
    void featuresAddedAfterTheLastRefreshAreNotABlankPicture() {
        PointDensity.Grid grid = new PointDensity.Grid(8);
        FeatureFilter.Box sea = new FeatureFilter.Box(124.0, 35.0, 124.2, 35.2);
        insert("PICTEST_LATE", Collections.nCopies(2_100, new double[]{124.1, 35.1}));
        try {
            assertThat(density.cells(grid, sea, "PICTEST_LATE", 2_001)).hasSize(1).first()
                    .extracting(PointDensity.Cell::count).isEqualTo(2_100L);
            assertThat(density.cells(grid, sea, "PICTEST_LATE", 0)).isEmpty();
        } finally {
            database.update("DELETE FROM spatial_features WHERE layer_code = 'PICTEST_LATE'");
        }
    }

    @Test
    void countingNowAndTheKeptCountsAgreeInEveryCell() {
        PointDensity now = new PointDensity(database, -1);
        PointDensity kept = new PointDensity(database, PostgisTileRepository.OVERVIEW_MAX_ZOOM);
        FeatureFilter.Box korea = new FeatureFilter.Box(124, 33, 132, 39);
        for (int zoom = 0; zoom <= PostgisTileRepository.OVERVIEW_MAX_ZOOM; zoom++) {
            PointDensity.Grid grid = new PointDensity.Grid(zoom);
            for (String layer : new String[]{null, "PICTEST_CROWD", "PARK"}) {
                assertThat(kept.cells(grid, korea, layer, 0)).as("zoom %s, layer %s", zoom, layer)
                        .isNotEmpty().containsExactlyElementsOf(now.cells(grid, korea, layer, 0));
            }
        }
    }
}
