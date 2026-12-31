package io.github.duduri97.spatial.gis;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Looks at the pixels. Runs on whichever database the active profile brings (see PostgisMapPictureTest). */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MapPictureTest {

    private static final String WMS = "/geoserver/spatial/wms";
    /** One feature far from the middle of the Korean grids, one of another layer next to it, and a crowd in the south. */
    private static final double LON = 129.3435, LAT = 36.0190;
    /** Too many in one place to be drawn one by one. */
    private static final double[] SPOT = {131.1234, 34.5678};
    /** More than /tiles/v1 shows one by one. */
    static final int CROWD = 20_500;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private CoordinateTransformService transform;
    @Autowired
    private PointDensity density;

    private final List<double[]> crowd = new ArrayList<>();

    @BeforeAll
    void seed() {
        clean();
        insert("PICTEST_ONE", List.<double[]>of(new double[]{LON, LAT}));
        insert("PICTEST_NEXT", List.<double[]>of(new double[]{LON + 0.0005, LAT}));
        Random random = new Random(7);
        for (int i = 0; i < CROWD; i++) {
            crowd.add(new double[]{126.3 + random.nextGaussian() * 0.05, 33.4 + random.nextGaussian() * 0.05});
        }
        insert("PICTEST_CROWD", crowd);
        insert("PICTEST_SPOT", Collections.nCopies(2_100, SPOT));
        afterSeed();
    }

    /** PostGIS keeps counts that have to be refreshed. */
    void afterSeed() {
    }

    @AfterAll
    void clean() {
        jdbc.update("DELETE FROM spatial_features WHERE layer_code LIKE 'PICTEST%'");
    }

    @ParameterizedTest
    @CsvSource({
            "EPSG:3857, 300000, 128, 128", "EPSG:3857, 300000, 384, 256", "EPSG:3857, 20000, 20, 490",
            "EPSG:5179, 300000, 128, 128", "EPSG:5179, 300000, 384, 256", "EPSG:5179, 300000, 500, 14", "EPSG:5179, 300000, 14, 14",
            "EPSG:5186, 300000, 128, 128", "EPSG:5186, 300000, 384, 256", "EPSG:5186, 300000, 498, 498", "EPSG:5186, 1000, 256, 256",
            "EPSG:4326, 3, 128, 384"})
    void aFeatureIsDrawnWhereItIs(String crs, double size, int pixelX, int pixelY) throws Exception {
        String box = boxWithFeatureAt(crs, size, pixelX, pixelY);
        BufferedImage picture = picture("PICTEST_ONE", crs, box);
        double sumX = 0, sumY = 0, n = 0;
        for (int x = Math.max(0, pixelX - 9); x < Math.min(512, pixelX + 9); x++) {
            for (int y = Math.max(0, pixelY - 9); y < Math.min(512, pixelY + 9); y++) {
                if (picture.getRGB(x, y) == 0xFF38BDF8) {
                    sumX += x + 0.5;
                    sumY += y + 0.5;
                    n++;
                }
            }
        }
        assertThat(n).as("pixels of the symbol").isGreaterThan(50);
        assertThat(sumX / n).isCloseTo(pixelX, within(0.7));
        assertThat(sumY / n).isCloseTo(pixelY, within(0.7));

        mockMvc.perform(info("PICTEST_ONE", crs, box, pixelX, pixelY)).andExpect(status().isOk())
                .andExpect(jsonPath("$.features[0].properties.distanceMeters").value(0.0));
    }

    @Test
    void aSymbolWhoseMiddleIsJustOutsideIsNotCutOff() throws Exception {
        for (int[] pixel : new int[][]{{-6, 250}, {518, 250}, {250, -6}, {250, 518}}) {
            BufferedImage picture = picture("PICTEST_ONE", "EPSG:5179", boxWithFeatureAt("EPSG:5179", 300_000, pixel[0], pixel[1]));
            assertThat(coloured(picture)).as("at %s, %s", pixel[0], pixel[1]).isBetween(20, 400);
        }
    }

    @Test
    void aClickFindsOnlyWhatIsUnderItAndOnlyInTheAskedLayer() throws Exception {
        // 1 km on 512 pixels: the other layer's feature is 23 pixels to the right.
        String box = boxWithFeatureAt("EPSG:5179", 1_000, 256, 256);
        mockMvc.perform(info("PICTEST_ONE", "EPSG:5179", box, 279, 256)).andExpect(jsonPath("$.features", hasSize(0)));
        mockMvc.perform(info("PICTEST_NEXT", "EPSG:5179", box, 279, 256))
                .andExpect(jsonPath("$.features[0].properties.layerCode").value("PICTEST_NEXT"));
        mockMvc.perform(info("PICTEST_ONE", "EPSG:5179", box, 266, 256)).andExpect(jsonPath("$.features", hasSize(1)));
        mockMvc.perform(info("PICTEST_ONE", "EPSG:5179", box, 256, 270)).andExpect(jsonPath("$.features", hasSize(0)));
        mockMvc.perform(info("spatial_features", "EPSG:5179", box, 266, 256))
                .andExpect(jsonPath("$.features[0].properties.layerCode").value("PICTEST_ONE"));
        // The layer that was clicked counts, not everything on the picture.
        mockMvc.perform(info("spatial_features", "EPSG:5179", box, 266, 256).param("QUERY_LAYERS", "spatial:PICTEST_NEXT"))
                .andExpect(jsonPath("$.features", hasSize(0)));
        mockMvc.perform(info("PICTEST_ONE", "EPSG:5179", box, 9_999, 256)).andExpect(status().isOk())
                .andExpect(jsonPath("$.features", hasSize(0)));
    }

    @Test
    void aCrowdIsShownAsDotsThatKeepItsShape() throws Exception {
        String box = "126.0,33.1,126.6,33.7";
        BufferedImage picture = picture("PICTEST_CROWD", "EPSG:4326", box);
        // Full in the middle, thin outside, nothing where nothing is. It used to be one blue square.
        double middle = share(picture, 226, 226, 60), side = share(picture, 60, 226, 60), corner = share(picture, 0, 0, 60);
        assertThat(middle).isGreaterThan(0.6).isGreaterThan(side * 1.5);
        assertThat(corner).isLessThan(0.02);
        assertThat(share(picture, 0, 0, 512)).isLessThan(0.7);
    }

    @ParameterizedTest
    @ValueSource(ints = {5, 9, 12, 13, 16})
    void theCellsContainEveryFeatureOnce(int zoom) {
        PointDensity.Grid grid = new PointDensity.Grid(zoom);
        FeatureFilter.Box all = new FeatureFilter.Box(125.5, 32.8, 127.2, 34.2);
        Collection<PointDensity.Cell> cells = density.cells(grid, all, "PICTEST_CROWD", 0);
        assertThat(cells.stream().mapToLong(PointDensity.Cell::count).sum()).isEqualTo(CROWD);
        for (PointDensity.Cell cell : cells.stream().limit(50).toList()) {
            long here = crowd.stream().filter(p -> grid.x(p[0]) == cell.x() && grid.y(p[1]) == cell.y()).count();
            assertThat(cell.count()).isEqualTo(here);
        }
    }

    @Test
    void theDotStandsInTheMiddleOfItsCell() throws Exception {
        // A tile of zoom 9 on 512 pixels: its cells are 8 pixels.
        double tile = 2 * 20037508.342789244 / 512;
        var spot = transform.transform(SPOT[0], SPOT[1], "EPSG:4326", "EPSG:3857");
        double minX = Math.floor(spot.x() / tile) * tile, minY = Math.floor(spot.y() / tile) * tile;
        BufferedImage picture = picture("PICTEST_SPOT", "EPSG:3857", minX + "," + minY + "," + (minX + tile) + "," + (minY + tile));
        double sumX = 0, sumY = 0, n = 0;
        for (int x = 0; x < 512; x++) {
            for (int y = 0; y < 512; y++) {
                int alpha = picture.getRGB(x, y) >>> 24;
                sumX += alpha * (x + 0.5);
                sumY += alpha * (y + 0.5);
                n += alpha;
            }
        }
        assertThat(sumX / n).isCloseTo(Math.floor((spot.x() - minX) / tile * 64) * 8 + 4, within(0.1));
        assertThat(sumY / n).isCloseTo(Math.floor((minY + tile - spot.y()) / tile * 64) * 8 + 4, within(0.1));
    }

    @Test
    void everyWayToAskForAllLayersGivesTheSameFullPicture() throws Exception {
        String box = "125.9,33.0,126.7,33.8";
        BufferedImage first = picture("ALL", "EPSG:4326", box);
        assertThat(share(first, 0, 0, 512)).isGreaterThan(0.03);
        for (String layers : new String[]{"", "all", " ", "spatial_features", "SPATIAL_FEATURES", "PICTEST_ONE,spatial:ALL"}) {
            assertThat(coloured(picture(layers, "EPSG:4326", box))).as("LAYERS=spatial:%s", layers).isEqualTo(coloured(first));
        }
        mockMvc.perform(get(WMS).param("LAYERS", "PICTEST_ONE,PICTEST_NEXT")).andExpect(status().isBadRequest());
        MockHttpServletResponse town = mockMvc.perform(get("/tiles/v1/14/13970/6344.mvt").param("layer", "all")).andReturn().getResponse();
        assertThat(town.getContentAsString()).contains("spatial_features", "subsurface_corridors");
        String all = mockMvc.perform(get("/tiles/v1/7/108/51.mvt").param("layer", "all")).andReturn().getResponse().getHeader("X-Feature-Count");
        assertThat(Integer.parseInt(all)).isGreaterThan(5);
        assertThat(mockMvc.perform(get("/tiles/v1/7/108/51.mvt")).andReturn().getResponse().getHeader("X-Feature-Count")).isEqualTo(all);
    }

    @Test
    void aFeatureOnTheBorderIsNotCountedForTheCellNextToIt() {
        // 129.375 is where cell 112640 of zoom 12 begins.
        PointDensity.Grid grid = new PointDensity.Grid(12);
        PointDensity countingNow = new PointDensity(jdbc, -1);
        int y = grid.y(34.2);
        insert("PICTEST_BORDER", List.<double[]>of(new double[]{129.375, 34.2}));
        try {
            assertThat(countingNow.cells(grid, 112_639, y, 112_639, y, "PICTEST_BORDER", 0)).isEmpty();
            assertThat(countingNow.cells(grid, 112_640, y, 112_640, y, "PICTEST_BORDER", 0)).hasSize(1);
        } finally {
            jdbc.update("DELETE FROM spatial_features WHERE layer_code = 'PICTEST_BORDER'");
        }
    }

    @Test
    void anOldTileWithTooManyFeaturesHoldsCountsInstead() throws Exception {
        // Zoom 7, 108/51: the south of Korea.
        MockHttpServletResponse wide = mockMvc.perform(get("/tiles/v1/7/108/51.mvt").param("layer", "PICTEST_CROWD"))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(Integer.parseInt(wide.getHeader("X-Feature-Count"))).isBetween(5, 38 * 38);
        assertThat(wide.getContentAsByteArray().length).isBetween(100, 40_000);
        assertThat(wide.getContentAsString()).contains("spatial_features_overview", "count").doesNotContain("layerCode");
        MockHttpServletResponse one = mockMvc.perform(get("/tiles/v1/7/108/51.mvt").param("layer", "PICTEST_ONE"))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(one.getContentAsString()).doesNotContain("overview");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"EPSG:3857 | -20037508,-20037508,20037508,20037508", "EPSG:5179 | -30000000,-30000000,30000000,30000000",
            "EPSG:4326 | -180,-90,180,90", "EPSG:5186 | 20000000,20000000,20000001,20000001", "EPSG:4326 | 126.98,37.56,126.9800001,37.5600001"})
    void unusualBoxesAreAnswered(String crs, String box) throws Exception {
        picture("spatial_features", crs, box);
        mockMvc.perform(info("spatial_features", crs, box, 256, 256)).andExpect(status().isOk());
    }

    @Test
    void wrongBoxesAndLayersAreRefused() throws Exception {
        mockMvc.perform(get(WMS).param("BBOX", "1,1,1,2")).andExpect(status().isBadRequest());
        mockMvc.perform(get(WMS).param("LAYERS", "spatial:A\0B")).andExpect(status().isBadRequest());
        mockMvc.perform(get(WMS).param("BBOX", "1,2,3").accept(MediaType.IMAGE_PNG)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
    }

    /** A square of `size` units in which the feature stands at the given pixel of 512. */
    private String boxWithFeatureAt(String crs, double size, int pixelX, int pixelY) {
        var at = transform.transform(LON, LAT, "EPSG:4326", crs);
        double minX = at.x() - size * pixelX / 512, maxY = at.y() + size * pixelY / 512;
        return minX + "," + (maxY - size) + "," + (minX + size) + "," + maxY;
    }

    private BufferedImage picture(String layer, String crs, String box) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(get(WMS).param("REQUEST", "GetMap").param("LAYERS", "spatial:" + layer)
                        .param("CRS", crs).param("BBOX", box).param("WIDTH", "512").param("HEIGHT", "512"))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(response.getContentType()).isEqualTo(MediaType.IMAGE_PNG_VALUE);
        return ImageIO.read(new ByteArrayInputStream(response.getContentAsByteArray()));
    }

    private static MockHttpServletRequestBuilder info(
            String layer, String crs, String box, int x, int y) {
        return get(WMS).param("REQUEST", "GetFeatureInfo").param("LAYERS", "spatial:" + layer).param("CRS", crs).param("BBOX", box)
                .param("WIDTH", "512").param("HEIGHT", "512").param("I", "" + x).param("J", "" + y);
    }

    private static int coloured(BufferedImage picture) {
        return (int) Math.round(share(picture, 0, 0, 512) * 512 * 512);
    }

    /** How much of a square of the picture has something on it. */
    private static double share(BufferedImage picture, int x1, int y1, int size) {
        int n = 0;
        for (int x = x1; x < x1 + size; x++) {
            for (int y = y1; y < y1 + size; y++) {
                n += picture.getRGB(x, y) >>> 24 > 0 ? 1 : 0;
            }
        }
        return (double) n / size / size;
    }

    void insert(String layer, List<double[]> places) {
        jdbc.batchUpdate("INSERT INTO spatial_features (layer_code, name, category, longitude, latitude, elevation) VALUES ('"
                + layer + "', 'P', 'TEST', ?, ?, 0)", places, 1_000, (statement, p) -> {
            statement.setDouble(1, p[0]);
            statement.setDouble(2, p[1]);
        });
    }
}
