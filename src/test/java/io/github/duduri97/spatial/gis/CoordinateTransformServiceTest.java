package io.github.duduri97.spatial.gis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class CoordinateTransformServiceTest {

    private final CoordinateTransformService service = new CoordinateTransformService();

    @Test
    void roundTripWgs84ToWebMercatorAndBack() {
        var mercator = service.transform(126.9780, 37.5665, "EPSG:4326", "EPSG:3857");
        assertThat(mercator.crs()).isEqualTo("EPSG:3857");
        assertThat(mercator.x()).isCloseTo(14135126.5, within(10.0));
        assertThat(mercator.y()).isCloseTo(4518376.4, within(10.0));

        var back = service.transform(mercator.x(), mercator.y(), "EPSG:3857", "EPSG:4326");
        assertThat(back.x()).isCloseTo(126.9780, within(0.0001));
        assertThat(back.y()).isCloseTo(37.5665, within(0.0001));
    }

    /** Expected values: Krueger series of order 6 on GRS80, checked against PostGIS in PostgisFeatureQueryTest. */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "EPSG:5179, Seoul City Hall, 126.9780, 37.5665,  953901.165, 1952032.081, 0.001",
            "EPSG:5179, Busan,           129.0756, 35.1796, 1143467.380, 1688281.982, 0.001",
            "EPSG:5179, Jeju,            126.5312, 33.4996,  910010.546, 1501279.789, 0.001",
            "EPSG:5179, Baengnyeong,     124.7100, 37.9600,  754888.673, 1999234.440, 0.001",
            "EPSG:5179, Ulleung,         130.9057, 37.4845, 1301138.678, 1948256.828, 0.01",
            "EPSG:5179, Dokdo,           131.8695, 37.2426, 1387643.541, 1924925.727, 0.01",
            "EPSG:5186, Seoul City Hall, 126.9780, 37.5665,  198056.367,  551885.031, 0.001",
            "EPSG:5186, Busan,           129.0756, 35.1796,  389076.804,  288993.756, 0.001",
            "EPSG:5186, Jeju,            126.5312, 33.4996,  156437.520,  100758.481, 0.001",
            "EPSG:5186, Baengnyeong,     124.7100, 37.9600,   -1258.702,  598034.852, 0.001",
            "EPSG:5186, Ulleung,         130.9057, 37.4845,  545504.597,  549956.439, 0.01",
            "EPSG:5186, Dokdo,           131.8695, 37.2426,  632201.536,  527067.034, 0.01"
    })
    void convertsKoreanCoordinatesToTheMillimetreAndBack(
            String crs, String place, double lon, double lat, double x, double y, double metres) {
        var there = service.transform(lon, lat, "EPSG:4326", crs);
        assertThat(there.crs()).isEqualTo(crs);
        assertThat(there.x()).isCloseTo(x, within(metres));
        assertThat(there.y()).isCloseTo(y, within(metres));

        // Eight decimals of a degree are 0.6 mm at most, and x, y above are rounded to 1 mm.
        double degrees = (metres + 0.002) / 88_000;
        var back = service.transform(x, y, crs, "EPSG:4326");
        assertThat(back.x()).isCloseTo(lon, within(degrees));
        assertThat(back.y()).isCloseTo(lat, within(degrees));
    }

    @Test
    void calculatesHaversineDistanceBetweenSeoulLandmarks() {
        // Seoul City Hall to Gwanghwamun Gate is ~1.05 km
        double dist = service.haversineMeters(126.9780, 37.5665, 126.9769, 37.5759);
        assertThat(dist).isBetween(950.0, 1150.0);
    }

    @Test
    void rejectsUnsupportedCrs() {
        assertThatThrownBy(() -> service.transform(126.9, 37.5, "EPSG:9999", "EPSG:4326"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported CRS");
    }
}
