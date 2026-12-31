package io.github.duduri97.spatial.gis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class MapViewTest {

    private final CoordinateTransformService transform = new CoordinateTransformService();

    @ParameterizedTest
    @CsvSource({"EPSG:3857, 14000000, 4300000", "EPSG:5179, 850000, 1650000", "EPSG:5186, 50000, 300000", "EPSG:4326, 125, 34"})
    void everyPixelOfAWidePictureLiesInTheBoxThatIsRead(String crs, double x, double y) {
        double size = "EPSG:4326".equals(crs) ? 4 : 400_000;
        MapView view = view(crs, x, y, x + size, y + size);
        FeatureFilter.Box box = view.visible(0).orElseThrow().box();
        for (int i = 0; i <= 512; i++) {
            for (double[] pixel : new double[][]{{i, 0}, {i, 512}, {0, i}, {512, i}, {i, i}}) {
                double[] at = view.toLonLat(pixel[0], pixel[1]).orElseThrow();
                // The highest point of a curved side may lie between two of the points that were looked at.
                assertThat(at[0]).isBetween(box.minLon() - 0.0002, box.maxLon() + 0.0002);
                assertThat(at[1]).isBetween(box.minLat() - 0.0002, box.maxLat() + 0.0002);
                double[] back = view.toPixel(at[0], at[1]);
                assertThat(back[0]).isCloseTo(pixel[0], within(0.01));
                assertThat(back[1]).isCloseTo(pixel[1], within(0.01));
            }
        }
    }

    @Test
    void cellsAreSevenToFifteenPixelsAndFitTheTilesOfTheirZoom() {
        double tile = MapView.WORLD_METERS / (1 << 9);
        MapView view = MapView.of(transform, 256, 256, "EPSG:3857", "0,0," + tile + "," + tile);
        MapView.Visible visible = view.visible(0).orElseThrow();
        assertThat(visible.densityGrid().zoom()).isEqualTo(9);
        assertThat(visible.densityCellPixels()).isCloseTo(8, within(1e-6));
        for (double size = 1; size < 1e8; size *= 1.7) {
            MapView.Visible any = view("EPSG:3857", 14_000_000, 4_500_000, 14_000_000 + size, 4_500_000 + size).visible(16).orElseThrow();
            // With 24 zooms the finest cells are 7 cm.
            assertThat(any.densityCellPixels()).isBetween(7.49, size < 40 ? 4_000 : 15.01);
        }
    }

    @Test
    void theWholeWorldAndPicturesFarAwayDoNotBreakTheKoreanGrids() {
        for (String crs : new String[]{"EPSG:5179", "EPSG:5186"}) {
            FeatureFilter.Box box = view(crs, -3e7, -3e7, 3e7, 3e7).visible(16).orElseThrow().box();
            assertThat(box.minLon()).isBetween(105.0, 115.01);
            assertThat(box.maxLon()).isBetween(139.99, 150.0);
            assertThat(box.minLat()).isBetween(15.0, 20.01);
            assertThat(box.maxLat()).isBetween(49.99, 55.0);
            assertThat(view(crs, 2e7, 2e7, 3e7, 3e7).visible(16)).isEmpty();
            assertThat(view(crs, 2e7, 2e7, 3e7, 3e7).toLonLat(256, 256)).isEmpty();
        }
        assertThat(view("EPSG:4326", -400, -400, 400, 400).visible(16).orElseThrow().box())
                .isEqualTo(new FeatureFilter.Box(-180, -90, 180, 90));
        assertThat(view("EPSG:4326", 0, 86, 1, 89).visible(0)).isEmpty();
        assertThat(view("EPSG:4326", 0, 0, 1, 1).toLonLat(513, 1)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"1,2,3", "NaN,1,2,3", "1,2,Infinity,3", "a,1,2,3", "1,1,1,2", "1,1,2,1", "-1.7e308,0,1.7e308,1"})
    void refusesBoxesWithoutAnArea(String bbox) {
        assertThatThrownBy(() -> MapView.of(transform, 512, 512, "EPSG:4326", bbox)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theThinnestBoxStillWorks() {
        MapView view = MapView.of(transform, 512, 512, "EPSG:4326", "1,1,1.0000000000000002,2");
        assertThat(view.visible(16).orElseThrow().densityCellPixels()).isGreaterThanOrEqualTo(7.49);
    }

    private MapView view(String crs, double x1, double y1, double x2, double y2) {
        return MapView.of(transform, 512, 512, crs, x1 + "," + y1 + "," + x2 + "," + y2);
    }
}
