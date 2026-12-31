package io.github.duduri97.spatial.gis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/** The same tests against PostGIS, where wide pictures read kept counts. Runs only where POSTGIS_TEST=true (CI). */
@ActiveProfiles("postgis")
@EnabledIfEnvironmentVariable(named = "POSTGIS_TEST", matches = "true")
class PostgisMapPictureTest extends MapPictureTest {

    @Autowired
    private PostgisTileRepository tiles;
    @Autowired
    private JdbcTemplate database;

    @Override
    void afterSeed() {
        tiles.refreshOverview();
    }

    @Test
    void countingNowAndTheKeptCountsAgreeInEveryCell() {
        PointDensity now = new PointDensity(database, -1);
        PointDensity kept = new PointDensity(database, PostgisTileRepository.OVERVIEW_MAX_ZOOM);
        FeatureFilter.Box korea = new FeatureFilter.Box(124, 33, 132, 39);
        for (int zoom = 0; zoom <= PostgisTileRepository.OVERVIEW_MAX_ZOOM; zoom++) {
            PointDensity.Grid grid = new PointDensity.Grid(zoom);
            for (String layer : new String[]{null, "PICTEST_CROWD", "PARK"}) {
                assertThat(kept.cells(grid, korea, layer)).as("zoom %s, layer %s", zoom, layer)
                        .isNotEmpty().containsExactlyElementsOf(now.cells(grid, korea, layer));
            }
        }
    }
}
