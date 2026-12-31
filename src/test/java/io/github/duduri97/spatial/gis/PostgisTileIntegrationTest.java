package io.github.duduri97.spatial.gis;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Needs a PostGIS database, so it runs only where POSTGIS_TEST=true (CI). */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("postgis")
@EnabledIfEnvironmentVariable(named = "POSTGIS_TEST", matches = "true")
class PostgisTileIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PostgisTileRepository tiles;

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM spatial_features WHERE layer_code = 'TILETEST'");
        jdbc.update("""
                INSERT INTO spatial_features (layer_code, name, category, longitude, latitude, elevation)
                SELECT 'TILETEST', 'T-' || i, 'TEST', 126.80 + (i * 7919 % 4001) * 0.0001, 37.40 + (i * 104729 % 3001) * 0.0001, 10
                FROM generate_series(1, 5000) i
                """);
        tiles.refreshOverview();
    }

    @Test
    void returnsTheSameNumberOfPointsAsV1ForEveryTile() throws Exception {
        long all = 0;
        for (int x = 13966; x <= 13974; x++) {
            for (int y = 6340; y <= 6348; y++) {
                long v1 = count(fetch("/tiles/v1/14/" + x + "/" + y + ".mvt"));
                long v2 = count(fetch("/tiles/v2/14/" + x + "/" + y + ".mvt"));
                assertThat(v2).as("tile 14/%d/%d", x, y).isEqualTo(v1);
                all += v2;
            }
        }
        assertThat(all).isGreaterThan(1000);
    }

    @Test
    void overviewKeepsEveryPointAtEveryZoom() {
        long points = jdbc.queryForObject("SELECT count(*) FROM spatial_features", Long.class);
        List<Long> perZoom = jdbc.queryForList("SELECT sum(n)::bigint FROM spatial_feature_overview GROUP BY z ORDER BY z", Long.class);
        assertThat(perZoom).hasSize(13).allMatch(n -> n == points);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM spatial_feature_overview WHERE tx <> gx >> 5 OR ty <> gy >> 5", Long.class)).isZero();
    }

    @Test
    void lowZoomTilesComeFromTheOverviewAndStaySmall() throws Exception {
        MockHttpServletResponse low = fetch("/tiles/v2/8/218/99.mvt");
        assertThat(low.getHeader("X-Tile-Source")).isEqualTo("overview");
        assertThat(count(low)).isBetween(1L, 38L * 38L);
        assertThat(low.getContentAsByteArray()[0]).isEqualTo((byte) 0x1A);
        assertThat(fetch("/tiles/v2/14/13970/6344.mvt").getHeader("X-Tile-Source")).isEqualTo("features");
    }

    @Test
    void tileQueryCanUseTheGistIndex() {
        List<String> plan = jdbc.execute((java.sql.Connection c) -> {
            try (var st = c.createStatement()) {
                st.execute("SET enable_seqscan = off");
                var lines = new java.util.ArrayList<String>();
                try (var rs = st.executeQuery("EXPLAIN SELECT id FROM spatial_features WHERE geom && ST_TileEnvelope(14, 13970, 6344, margin => 0.08)")) {
                    while (rs.next()) {
                        lines.add(rs.getString(1));
                    }
                }
                st.execute("RESET enable_seqscan");
                return lines;
            }
        });
        assertThat(String.join("\n", plan)).contains("idx_spatial_geom");
    }

    @Test
    void rejectsTilesOutsideTheGridAndReturnsEmptyTilesForTheSea() throws Exception {
        mockMvc.perform(get("/tiles/v2/3/8/0.mvt")).andExpect(status().isBadRequest());
        assertThat(fetch("/tiles/v2/14/0/0.mvt").getContentAsByteArray()).isEmpty();
        assertThat(fetch("/tiles/v2/6/0/0.mvt").getContentAsByteArray()).isEmpty();
    }

    @Test
    void allIsEveryLayerAndNotALayerOfThatName() throws Exception {
        String tile = "/tiles/v2/8/218/99.mvt";
        long everything = count(mockMvc.perform(get(tile)).andReturn().getResponse());
        assertThat(everything).isPositive();
        assertThat(count(mockMvc.perform(get(tile).param("layer", "all")).andReturn().getResponse())).isEqualTo(everything);
        mockMvc.perform(get(tile).param("layer", "A\0B")).andExpect(status().isBadRequest());
    }

    private MockHttpServletResponse fetch(String url) throws Exception {
        return mockMvc.perform(get(url).param("layer", "TILETEST")).andExpect(status().isOk()).andReturn().getResponse();
    }

    private static long count(MockHttpServletResponse r) {
        return Long.parseLong(r.getHeader("X-Feature-Count"));
    }
}
