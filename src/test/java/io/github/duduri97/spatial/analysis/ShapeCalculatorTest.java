package io.github.duduri97.spatial.analysis;

import io.github.duduri97.spatial.analysis.ShapeCalculator.Overlaid;
import io.github.duduri97.spatial.gis.CoordinateTransformService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.operation.valid.IsValidOp;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.junit.jupiter.api.Assertions.assertTimeout;

class ShapeCalculatorTest {

    /** The two demo zones of PublishedLayerService. 0.0003 degrees of latitude are between them. */
    private static final String NORTH = box(126.9745, 37.5665, 126.9785, 37.5692);
    private static final String SOUTH = box(126.9775, 37.5638, 126.9815, 37.5662);

    private final ObjectMapper json = new ObjectMapper();
    private final ShapeCalculator calculator = new ShapeCalculator(new CoordinateTransformService());

    /** The exact area between two meridians and two parallels on the GRS80 ellipsoid is known. */
    @ParameterizedTest
    @CsvSource({
            "126.9745, 37.5665, 126.9785, 37.5692, 0.000001",
            "126.9, 37.5, 127.013, 37.59, 0.000001",
            "131.81, 37.2, 131.923, 37.29, 0.000001",
            "126.7, 37.3, 127.25, 37.75, 0.00001",
            "126.4, 37.0, 127.5, 37.89, 0.0001",
            "-58.5, -34.7, -58.4, -34.6, 0.000001",
            "-0.05, -0.05, 0.05, 0.05, 0.000001"})
    void areaMatchesTheEllipsoid(double west, double south, double east, double north, double tolerance) {
        double exact = exactArea(west, south, east, north);
        assertThat(calculator.measure(shape(box(west, south, east, north))).areaSqm()).isCloseTo(exact, within(exact * tolerance));
    }

    @Test
    void holesAreNotPartOfTheArea() {
        double whole = calculator.measure(shape(box(127.0, 37.0, 127.1, 37.1))).areaSqm();
        double hole = calculator.measure(shape(box(127.02, 37.02, 127.05, 37.05))).areaSqm();
        Geometry ring = shape("""
                {"type":"Polygon","coordinates":[[[127.0,37.0],[127.1,37.0],[127.1,37.1],[127.0,37.1],[127.0,37.0]],
                [[127.02,37.02],[127.05,37.02],[127.05,37.05],[127.02,37.05],[127.02,37.02]]]}""");
        // The plane is laid around a different middle, hence not exactly equal.
        assertThat(calculator.measure(ring).areaSqm()).isCloseTo(whole - hole, within(whole * 1e-6));
        assertThat(ring.contains(ring.getFactory().createPoint(calculator.measure(ring).pointInside()))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(doubles = {0.1, 10, 1_000, 50_000})
    void bufferTellsTheAreaOfTheShapeItReturns(double meters) {
        Geometry circle = calculator.buffer(shape("{\"type\":\"Point\",\"coordinates\":[126.98,37.57]}"), meters);
        assertThat(IsValidOp.isValid(circle)).isTrue();
        double area = calculator.measureResult(circle).areaSqm();
        // 64 corners: 0.16% less than the circle. At 10 cm the millimetre grid is visible.
        assertThat(area).isCloseTo(Math.PI * meters * meters * 0.99839, within(area * (meters < 1 ? 0.03 : 0.0002)));
        Geometry readAgain = shape(json.writeValueAsString(GeoJsonShapes.write(circle)));
        assertThat(readAgain.equalsExact(circle, 1e-12) || readAgain.norm().equalsExact(circle.norm(), 1e-12)).isTrue();
    }

    /** JTS alone answers 28.0, 265.3 and 0.002 square kilometres for the first three. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "[127,37],[127.003,37.003],[127.003,37],[127,37.003],[127,37] | 3000",
            "[127,37],[127.003,37.003],[127.003,37],[127,37.003],[127,37] | 10000",
            "[126.9999925,37],[127.0000003,37.000001],[126.9999947,36.9999995],[126.9999925,37] | 1000",
            "[127.00041,37.00032],[127.00084,37.00022],[127.00072,37.00018],[127.00041,37.00032],[127.00063,37.00031],[127.00084,37.00015],[127.00041,37.00032] | 2916",
            "[127,37],[127,37],[127.003,37],[127.003,37.003],[127,37],[127,37] | 3000",
            "[127,37],[127.01,37],[127,37] | 2000",
            "[127,37],[127.01,37.01] | 50"})
    void theBufferOfALineIsNeverSmallerThanACircle(String positions, double meters) {
        for (String type : new String[]{"LineString", "MultiLineString"}) {
            Geometry line = shape("{\"type\":\"" + type + "\",\"coordinates\":" + (type.startsWith("M") ? "[[" + positions + "]]" : "[" + positions + "]") + "}");
            Geometry buffer = calculator.buffer(line, meters);
            assertThat(calculator.measureResult(buffer).areaSqm()).isGreaterThan(Math.PI * meters * meters * 0.998);
            assertThat(buffer.contains(line)).isTrue();
        }
    }

    /** None of these has a crossing. Before the limits, each took from 20 seconds to more than a minute. */
    @Test
    void manyPartsAndCloseZigzagsAreRefusedSoon() {
        String row = IntStream.range(0, 10_000).mapToObj(i -> "[" + (127 + i * 0.000089) + ",0]").collect(Collectors.joining(","));
        assertTimeout(Duration.ofSeconds(5), () -> assertThatThrownBy(() -> calculator.buffer(
                shape("{\"type\":\"MultiPoint\",\"coordinates\":[" + row + "]}"), 1)).hasMessageContaining("too many corners"));
        for (double length : new double[]{0.008, 0.03}) {
            Geometry a = shape(zigzag(0, length)), b = shape(zigzag(-0.0011, length));
            assertTimeout(Duration.ofSeconds(5), () -> assertThatThrownBy(() -> calculator.overlay(a, b)).hasMessageContaining("too complex"));
        }
    }

    /** A zigzag whose lines all lie within one grid cell: no crossing before rounding, all of them after it. */
    @Test
    void linesWithinOneGridCellAreRefusedSoon() {
        String lines = IntStream.range(0, 4_000).mapToObj(i -> "[" + (127 + (i % 4 == 0 || i % 4 == 3 ? -1 : 1) * (0.001 + i / 2 * 1e-7)) + "," + (37 + i / 2 * 1e-13) + "]")
                .collect(Collectors.joining(",", "{\"type\":\"LineString\",\"coordinates\":[", "]}"));
        assertTimeout(Duration.ofSeconds(5), () -> assertThatThrownBy(() -> calculator.overlay(shape(lines), shape(box(126.6, 36.6, 127.4, 37.4))))
                .hasMessageContaining("too complex"));
    }

    /** 1,000 lines through the grid cells of 1,400 corners, without a crossing: 1.4 million bends, 10 seconds and 1.3 GB. */
    @Test
    void linesPassingNextToManyCornersAreRefusedSoon() {
        String lines = IntStream.range(0, 1_000).mapToObj(k -> "[[" + (127 + (-100_000 + k) * 1e-8) + ",37],[" + (127 + (100_000 + k) * 1e-8) + ",37.00000001]]").collect(Collectors.joining(","));
        String corners = IntStream.range(0, 1_400).mapToObj(i -> "[" + (127 + (-50_000 + 20 * i) * 1e-8) + ",37]").collect(Collectors.joining(","));
        Geometry shape = shape("{\"type\":\"MultiLineString\",\"coordinates\":[" + lines + ",[" + corners + "]]}");
        assertTimeout(Duration.ofSeconds(5), () -> assertThatThrownBy(() -> calculator.overlay(shape, shape(box(126.6, 36.6, 127.4, 37.4))))
                .hasMessageContaining("too complex"));
    }

    /** The buffers of these three lines end up about one grid cell apart. */
    @Test
    void buffersThatAlmostTouchStayValidWhenSentBack() {
        Geometry buffer = calculator.buffer(shape("""
                {"type":"MultiLineString","coordinates":[[[126.99999916355127,37.00000026226588],[126.99998659437621,37.00000420329128]],
                [[126.99999896281133,36.99999838644548],[126.99998639363628,37.000002327470895]],
                [[126.99999733761928,36.999996957257586],[126.99998476844424,37.00000089828299]]]}"""), 0.1);
        assertThat(IsValidOp.isValid(shape(json.writeValueAsString(GeoJsonShapes.write(buffer))))).isTrue();
    }

    @Test
    void aLineShorterThanTheCalculationCanTellHasTheBufferOfAPoint() {
        for (String line : new String[]{"[127,37],[127.00000000000001,37]", "[127,37],[127.00000000000001,37],[127,37]"}) {
            assertThat(calculator.measureResult(calculator.buffer(shape("{\"type\":\"LineString\",\"coordinates\":[" + line + "]}"), 10)).areaSqm())
                    .isCloseTo(313.65, within(0.1));
        }
    }

    /** Every one of 1,000 points is equally far from every edge of the circle around them. */
    @Test
    void shapesThatAreEverywhereEquallyFarApartAreMeasuredSoon() {
        String points = IntStream.range(0, 1_000).mapToObj(i -> "[" + (127 + i % 100 * 1e-9) + "," + (37 + i / 100 * 1e-9) + "]")
                .collect(Collectors.joining(",", "{\"type\":\"MultiPoint\",\"coordinates\":[", "]}"));
        String circle = IntStream.range(0, 5_000).mapToObj(i -> "[" + (127 + 0.01 * Math.cos(i * 1.2e-3) / Math.cos(Math.toRadians(37))) + "," + (37 + 0.01 * Math.sin(i * 1.2e-3)) + "]")
                .collect(Collectors.joining(",", "{\"type\":\"LineString\",\"coordinates\":[", "]}"));
        assertTimeout(Duration.ofSeconds(10), () -> assertThat(calculator.overlay(shape(points), shape(circle)).distanceMeters()).isBetween(1_100.0, 1_115.0));
    }

    @Test
    void aThousandIslandsHaveABuffer() {
        String islands = IntStream.range(0, 1_000).mapToObj(i -> box(127 + i % 40 * 0.002, 37 + i / 40 * 0.002, 127.0005 + i % 40 * 0.002, 37.0005 + i / 40 * 0.002))
                .map(polygon -> polygon.substring(polygon.indexOf("[[["), polygon.lastIndexOf(']') + 1))
                .collect(Collectors.joining(",", "{\"type\":\"MultiPolygon\",\"coordinates\":[", "]}"));
        Geometry shape = shape(islands), buffer = calculator.buffer(shape, 10);
        assertThat(buffer.getNumGeometries()).isEqualTo(1_000);
        assertThat(buffer.contains(shape)).isTrue();
        assertThat(IsValidOp.isValid(buffer)).isTrue();
        assertThat(Stream.of(buffer.getCoordinates())).allMatch(c -> ShapeCalculator.GRID.makePrecise(c.x) == c.x && ShapeCalculator.GRID.makePrecise(c.y) == c.y);
        assertThat(calculator.buffer(shape, 100).getNumGeometries()).isEqualTo(1);
    }

    @Test
    void aBufferEndsBeforeLatitude85() {
        assertThatThrownBy(() -> calculator.buffer(shape("{\"type\":\"Point\",\"coordinates\":[10,84.99]}"), 5_000)).hasMessageContaining("latitude 85");
    }

    @Test
    void aPointOnASlantedEdgeHasAnIntersection() {
        Overlaid tiny = calculator.overlay(
                shape("{\"type\":\"Polygon\",\"coordinates\":[[[127.00000008483234,37.00000002599824],[127.00000003653906,37.00000007939159],[127.00000009767142,37.000000004153044],[127.00000008483234,37.00000002599824]]]}"),
                shape("{\"type\":\"Polygon\",\"coordinates\":[[[127.00000008154736,37.00000005401271],[127.00000005553935,37.000000011307996],[127.00000002305353,37.00000000939656],[127.00000008154736,37.00000005401271]]]}"));
        assertThat(tiny.intersects()).isTrue();
        assertThat(tiny.intersection().isEmpty()).isFalse();
        for (int i = 1; i < 200; i++) {
            Geometry triangle = shape("{\"type\":\"Polygon\",\"coordinates\":[[[127,37],[127.0007,37.0003],[127,37.001],[127,37]]]}");
            double part = i / 200.0;
            Overlaid both = calculator.overlay(triangle, shape(String.format(Locale.ROOT, "{\"type\":\"Point\",\"coordinates\":[%.8f,%.8f]}", 127 + 0.0007 * part, 37 + 0.0003 * part)));
            assertThat(both.intersection().isEmpty()).isEqualTo(!both.intersects());
        }
    }

    private static String zigzag(double shift, double length) {
        return IntStream.range(0, 10_000).mapToObj(i -> String.format(Locale.ROOT, "[%.7f,%.7f]", 127 + shift + i * 1e-7 + i % 2 * length, 37 + i % 2 * length))
                .collect(Collectors.joining(",", "{\"type\":\"LineString\",\"coordinates\":[", "]}"));
    }

    @Test
    void theDemoZonesAreApart() {
        Overlaid apart = calculator.overlay(shape(NORTH), shape(SOUTH));
        assertThat(apart.intersects()).isFalse();
        assertThat(apart.intersection().isEmpty()).isTrue();
        assertThat(apart.distanceMeters()).isCloseTo(33.3, within(0.05));

        Overlaid closer = calculator.overlay(shape(NORTH), calculator.buffer(shape(SOUTH), 50));
        assertThat(closer.intersects()).isTrue();
        assertThat(calculator.measureResult(closer.intersection()).areaSqm()).isPositive();
    }

    @Test
    void touchingShapesIntersectWithoutArea() {
        Overlaid touching = calculator.overlay(shape(box(127.0, 37.0, 127.01, 37.01)), shape(box(127.01, 37.0, 127.02, 37.01)));
        assertThat(touching.intersects()).isTrue();
        assertThat(touching.intersection().getGeometryType()).isEqualTo("LineString");
        assertThat(calculator.measureResult(touching.intersection()).areaSqm()).isZero();
    }

    @Test
    void writtenRingsFollowTheRightHandRule() {
        String text = json.writeValueAsString(GeoJsonShapes.write(shape(
                "{\"type\":\"Polygon\",\"coordinates\":[[[0,0],[0,0.3],[0.3,0.3],[0.3,0],[0,0]],[[0.1,0.1],[0.2,0.1],[0.2,0.2],[0.1,0.2],[0.1,0.1]]]}")));
        assertThat(text).isEqualTo("{\"type\":\"Polygon\",\"coordinates\":[[[0.0,0.0],[0.3,0.0],[0.3,0.3],[0.0,0.3],[0.0,0.0]],"
                + "[[0.1,0.1],[0.1,0.2],[0.2,0.2],[0.2,0.1],[0.1,0.1]]]}");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "{\"type\":\"Polygon\",\"coordinates\":[[[127,37],[127.1,37.1],[127.1,37],[127,37.1],[127,37]]]} | Self-intersection at 127.050000, 37.050000",
            "{\"type\":\"Polygon\",\"coordinates\":[[[127,37],[127.1,37],[127.1,37.1],[127,37.1]]]} | not closed",
            "{\"type\":\"Polygon\",\"coordinates\":[[[127,37],[127.1,37],[127,37]]]} | at least 4",
            "{\"type\":\"Polygon\",\"coordinates\":[]} | empty",
            "{\"type\":\"LineString\",\"coordinates\":[[127,37]]} | at least 2",
            "{\"type\":\"Point\",\"coordinates\":[999,37]} | out of range",
            "{\"type\":\"Point\",\"coordinates\":[37.5,127]} | out of range",
            "{\"type\":\"Point\",\"coordinates\":[\"127\",37]} | [longitude, latitude]",
            "{\"type\":\"Point\",\"coordinates\":[1e999,37]} | out of range",
            "{\"type\":\"Circle\",\"coordinates\":[127,37]} | unsupported type",
            "{\"type\":\"Feature\",\"geometry\":null} | must be a GeoJSON geometry",
            "[1,2] | must be a GeoJSON geometry"})
    void brokenShapesAreRefusedWithAReason(String geoJson, String reason) {
        assertThatThrownBy(() -> shape(geoJson)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(reason);
    }

    @Test
    void limitsAreChecked() {
        assertThatThrownBy(() -> calculator.measure(shape(box(126, 37, 127.2, 37.5)))).hasMessageContaining("too large");
        assertThatThrownBy(() -> calculator.buffer(shape(box(126.5, 37, 127, 37.1)), 40_000)).hasMessageContaining("too large");
        assertThatThrownBy(() -> calculator.buffer(shape("{\"type\":\"Point\",\"coordinates\":[179.999,37]}"), 1_000)).hasMessageContaining("180th");
        assertThatThrownBy(() -> shape(line(10_001, i -> 127 + i * 1e-5, i -> 37))).hasMessageContaining("more than 10000");
        assertThatThrownBy(() -> calculator.measure(shape(line(10_000, i -> 127 + i * 1e-5, i -> 37 + i % 2 * 0.5)))).hasMessageContaining("too complex");
    }

    /** Each of these ran out of memory or did not end before the crossings were counted first. */
    @Test
    void shapesThatWouldNotEndAreRefusedQuickly() {
        Geometry zigzag = shape(line(10_000, i -> 127 + i * 5e-6, i -> 37 + i % 2 * 0.009));
        Geometry star = shape(line(10_000, i -> 127 + 0.004 * Math.cos(Math.PI * i * 1.0001), i -> 37 + 0.004 * Math.sin(Math.PI * i * 1.0001)));
        Geometry comb = shape(comb(false));
        Geometry crossedComb = shape(comb(true));
        assertTimeout(Duration.ofSeconds(20), () -> {
            for (double meters : new double[]{500, 5_000}) {
                assertThatThrownBy(() -> calculator.buffer(zigzag, meters)).hasMessageContaining("too complex");
            }
            assertThatThrownBy(() -> calculator.buffer(star, 5)).hasMessageContaining("too complex");
            assertThatThrownBy(() -> calculator.overlay(comb, crossedComb)).hasMessageContaining("too complex");
        });
    }

    private Geometry shape(String geoJson) {
        return GeoJsonShapes.read(json.readTree(geoJson), "geometry");
    }

    private static String box(double west, double south, double east, double north) {
        return String.format(Locale.ROOT, "{\"type\":\"Polygon\",\"coordinates\":[[[%1$s,%2$s],[%3$s,%2$s],[%3$s,%4$s],[%1$s,%4$s],[%1$s,%2$s]]]}",
                west, south, east, north);
    }

    private interface Along {
        double at(int i);
    }

    private static String line(int positions, Along lon, Along lat) {
        return IntStream.range(0, positions).mapToObj(i -> "[" + lon.at(i) + "," + lat.at(i) + "]")
                .collect(Collectors.joining(",", "{\"type\":\"LineString\",\"coordinates\":[", "]}"));
    }

    /** A polygon with 1,200 long teeth, upright or lying: two of them cross 1.4 million times and more. */
    private static String comb(boolean lying) {
        String ring = IntStream.range(0, 1_200).boxed().flatMap(i -> {
            double at = i * 1e-5;
            return Stream.of(new double[]{at, 0}, new double[]{at, 0.012}, new double[]{at + 5e-6, 0.012}, new double[]{at + 5e-6, 0});
        }).map(p -> lying ? new double[]{p[1] - 0.0005, p[0]} : p)
                .map(p -> "[" + (127 + p[0]) + "," + (37 + p[1]) + "]").collect(Collectors.joining(","));
        String back = lying ? "[126.999,37.012],[126.999,37]" : "[127.012,36.999],[127,36.999]";
        String first = lying ? "[126.9995,37.0]" : "[127.0,37.0]";
        return "{\"type\":\"Polygon\",\"coordinates\":[[" + ring + "," + back + "," + first + "]]}";
    }

    private static double exactArea(double west, double south, double east, double north) {
        double a = 6_378_137.0;
        double f = 1 / 298.257222101;
        double b = a * (1 - f);
        return b * b / 2 * Math.toRadians(east - west) * (zone(north, f) - zone(south, f));
    }

    private static double zone(double lat, double f) {
        double e = Math.sqrt(f * (2 - f));
        double s = Math.sin(Math.toRadians(lat));
        return s / (1 - e * e * s * s) + Math.log((1 + e * s) / (1 - e * s)) / (2 * e);
    }
}
