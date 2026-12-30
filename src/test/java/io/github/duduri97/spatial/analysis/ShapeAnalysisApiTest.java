package io.github.duduri97.spatial.analysis;

import io.github.duduri97.spatial.gis.FeaturesWithin;
import io.github.duduri97.spatial.gis.PlainFeaturesWithin;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Runs on H2, PostgreSQL, or PostGIS (see PostgisShapeAnalysisTest). */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ShapeAnalysisApiTest {

    static final String LAYER = "SHAPETEST";
    static final String NORTH_ZONE = "{\"type\":\"Polygon\",\"coordinates\":[[[126.9745,37.5665],[126.9785,37.5665],[126.9785,37.5692],[126.9745,37.5692],[126.9745,37.5665]]]}";
    /** 126.0-126.4: away from the demo features. */
    static final Map<String, String> SHAPES = new LinkedHashMap<>(Map.of(
            "slanted", polygon("[[126.05,36.05],[126.33,36.11],[126.21,36.36],[126.05,36.05]]"),
            "with a hole", polygon("[[126.0,36.0],[126.4,36.0],[126.4,36.4],[126.0,36.4],[126.0,36.0]],[[126.1,36.1],[126.2,36.1],[126.2,36.3],[126.1,36.3],[126.1,36.1]]"),
            "two parts", "{\"type\":\"MultiPolygon\",\"coordinates\":[[[[126.0,36.0],[126.1,36.0],[126.1,36.1],[126.0,36.1],[126.0,36.0]]],[[[126.3,36.3],[126.4,36.3],[126.4,36.4],[126.3,36.4],[126.3,36.3]]]]}",
            "a thin diagonal", polygon("[[126.0,36.0],[126.02,36.0],[126.4,36.38],[126.4,36.4],[126.38,36.4],[126.0,36.02],[126.0,36.0]]"),
            "many corners", polygon("[" + circle(126.2, 36.2, 0.18, 700) + "]"),
            "the sea", polygon("[[125.0,35.0],[125.1,35.0],[125.1,35.1],[125.0,35.1],[125.0,35.0]]")));

    record Position(long id, double lon, double lat) {
    }

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    ObjectMapper json;
    @Autowired
    FeaturesWithin featuresWithin;

    private List<Position> positions;

    @BeforeAll
    void seed() {
        clean();
        Random random = new Random(7);
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < 5_000; i++) {
            rows.add(new Object[]{LAYER, "S-" + i, 126.0 + random.nextDouble() * 0.4, 36.0 + random.nextDouble() * 0.4});
        }
        // On an edge, on a corner, on the edge of the hole, inside the hole, just outside.
        for (double[] p : new double[][]{{126.0, 36.05}, {126.0, 36.0}, {126.4, 36.4}, {126.1, 36.2}, {126.2, 36.3}, {126.15, 36.2}, {125.9999999, 36.05}}) {
            rows.add(new Object[]{LAYER, "edge", p[0], p[1]});
        }
        jdbc.batchUpdate("INSERT INTO spatial_features (layer_code, name, category, longitude, latitude, elevation) VALUES (?, ?, 'TEST', ?, ?, 1)", rows);
        positions = jdbc.query("SELECT id, longitude, latitude FROM spatial_features WHERE layer_code = ? ORDER BY id",
                (rs, i) -> new Position(rs.getLong(1), rs.getDouble(2), rs.getDouble(3)), LAYER);
    }

    @AfterAll
    void clean() {
        jdbc.update("DELETE FROM spatial_features WHERE layer_code = ?", LAYER);
    }

    @Test
    void findsWhatRayCastingFinds() throws Exception {
        for (var shape : SHAPES.entrySet()) {
            List<Long> expected = positions.stream()
                    .filter(p -> inside(json.readTree(shape.getValue()), p.lon(), p.lat())).map(Position::id).toList();
            JsonNode answer = ask("features-within", "{\"geometry\":" + shape.getValue() + ",\"layer\":\"shapetest\",\"limit\":1000}");
            assertThat(answer.get("matched").asInt()).as(shape.getKey()).isEqualTo(expected.size());
            assertThat(answer.get("features").valueStream().map(f -> f.get("id").asLong()).toList())
                    .as(shape.getKey()).isEqualTo(expected.stream().limit(1000).toList());
            assertThat(answer.get("truncated").asBoolean()).isEqualTo(expected.size() > 1000);
        }
        assertThat(positions.stream().filter(p -> inside(json.readTree(SHAPES.get("with a hole")), p.lon(), p.lat())).count()).isGreaterThan(3_000);
    }

    @Test
    void aFeatureOnTheEdgeCounts() throws Exception {
        JsonNode answer = ask("features-within", "{\"geometry\":" + NORTH_ZONE + ",\"layer\":\"LANDMARK\"}");
        assertThat(answer.get("matchedByLayer").get("LANDMARK").asInt()).isEqualTo(1);
        assertThat(answer.get("features").get(0).get("properties").get("name").asString()).isEqualTo("Seoul City Hall");
        assertThat(answer.get("features").get(0).get("geometry").get("coordinates").get(0).asDouble()).isEqualTo(126.978);
        assertThat(answer.get("areaSqm").asDouble()).isCloseTo(105_897.28, within(0.02));

        JsonNode countOnly = ask("features-within", "{\"geometry\":" + NORTH_ZONE + ",\"limit\":0,\"layer\":\"ALL\"}");
        // Other tests may have left points here in a database that stays.
        assertThat(countOnly.get("matched").asInt()).isPositive();
        assertThat(countOnly.get("matchedByLayer").get("LANDMARK").asInt()).isEqualTo(1);
        assertThat(countOnly.get("features").size()).isZero();
        assertThat(countOnly.get("truncated").asBoolean()).isTrue();
    }

    @Test
    void measuresBuffersAndOverlaysOverHttp() throws Exception {
        JsonNode line = ask("measure", "{\"geometry\":{\"type\":\"LineString\",\"coordinates\":[[127.0,37.0],[127.0,37.01]]}}");
        assertThat(line.get("areaSqm").asDouble()).isZero();
        assertThat(line.get("lengthMeters").asDouble()).isCloseTo(1_109.8, within(0.1));

        JsonNode widest = ask("buffer", "{\"geometry\":{\"type\":\"Point\",\"coordinates\":[126.98,37.57]},\"distanceMeters\":50000}");
        JsonNode buffer = ask("buffer", "{\"geometry\":{\"type\":\"Feature\",\"geometry\":" + NORTH_ZONE + "},\"distanceMeters\":100}");
        JsonNode again = ask("measure", "{\"geometry\":" + buffer.get("geometry") + "}");
        assertThat(again.get("areaSqm").asDouble()).isEqualTo(buffer.get("areaSqm").asDouble());
        assertThat(widest.get("areaSqm").asDouble()).isGreaterThan(7.8e9);

        JsonNode common = ask("overlay", "{\"a\":" + NORTH_ZONE + ",\"b\":" + buffer.get("geometry") + "}");
        assertThat(common.get("intersects").asBoolean()).isTrue();
        assertThat(common.get("overlapAreaSqm").asDouble()).isCloseTo(105_897.28, within(0.1));
        JsonNode apart = ask("overlay", "{\"a\":" + NORTH_ZONE + ",\"b\":{\"type\":\"Point\",\"coordinates\":[126.98,37.56]}}");
        assertThat(apart.get("intersects").asBoolean()).isFalse();
        assertThat(apart.get("intersection").isNull()).isTrue();
        assertThat(apart.get("distanceMeters").asDouble()).isGreaterThan(700);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "measure | {} | geometry must be a GeoJSON geometry",
            "measure | [] | must be a JSON object",
            "measure | {\"geometry\": | must be a JSON object",
            "overlay | {\"a\":{\"type\":\"Point\",\"coordinates\":[127,37]}} | b must be a GeoJSON geometry",
            "buffer | {\"geometry\":{\"type\":\"Point\",\"coordinates\":[127,37]}} | distanceMeters must be a number",
            "buffer | {\"geometry\":{\"type\":\"Point\",\"coordinates\":[127,37]},\"distanceMeters\":-5} | distanceMeters must be a number",
            "features-within | {\"geometry\":{\"type\":\"Point\",\"coordinates\":[127,37]}} | Polygon or MultiPolygon",
            "features-within | {\"geometry\":{\"type\":\"Point\",\"coordinates\":[127,37]},\"limit\":1001} | limit must be a number",
            "features-within | {\"geometry\":{\"type\":\"Point\",\"coordinates\":[127,37]},\"limit\":1.9} | limit must be a whole number",
            "features-within | {\"geometry\":{\"type\":\"Point\",\"coordinates\":[127,37]},\"layer\":5} | layer must be a text"})
    void wrongRequestsGetAReason(String address, String body, String reason) throws Exception {
        send(address, body).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"))
                .andExpect(jsonPath("$.message").value(containsString(reason)));
    }

    /** Jackson keeps such integers, and throws when asked for a double. */
    @Test
    void anIntegerOfFourHundredDigitsIsRefused() throws Exception {
        String huge = "1" + "0".repeat(400), point = "{\"type\":\"Point\",\"coordinates\":[127,37]}";
        for (String[] request : new String[][]{
                {"measure", "{\"geometry\":{\"type\":\"Point\",\"coordinates\":[127," + huge + "]}}"},
                {"buffer", "{\"geometry\":" + point + ",\"distanceMeters\":" + huge + "}"},
                {"features-within", "{\"geometry\":" + NORTH_ZONE + ",\"limit\":" + huge + "}"},
                {"features-within", "{\"geometry\":" + NORTH_ZONE + ",\"layer\":\"A\\u0000B\"}"}}) {
            send(request[0], request[1]).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        }
    }

    @Test
    void largeBodiesAndMissingKeysAreRefused() throws Exception {
        send("measure", "{\"geometry\":\"" + "x".repeat(1_048_576) + "\"}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("The request is larger than 1 MB"));
        mockMvc.perform(post("/openapi/v1/analysis/measure").contentType(MediaType.APPLICATION_JSON).content("{\"geometry\":" + NORTH_ZONE + "}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void withoutPostgisReadingStopsAtALimit() {
        var few = new PlainFeaturesWithin(jdbc, 100);
        assertThatThrownBy(() -> few.find(GeoJsonShapes.read(json.readTree(SHAPES.get("with a hole")), "g"), LAYER, 10))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("More than 100 features");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "{\"type\":\"AREA_LENGTH\",\"lon1\":126.97,\"lat1\":37.56} | lon2",
            "{\"type\":\"DISTANCE\",\"lon1\":999,\"lat1\":999,\"lon2\":0,\"lat2\":0} | 180",
            "{\"type\":\"INTERSECT_CHECK\",\"lon1\":126.97,\"lat1\":37.56,\"lon2\":126.98,\"lat2\":37.56,\"geometry\":{\"type\":\"Point\"}} | /openapi/v1/analysis",
            "{\"type\":\"ERASE\",\"lon1\":126.97,\"lat1\":37.56} | Unsupported analysis type"})
    void theOldAddressNoLongerInventsAnswers(String body, String reason) throws Exception {
        mockMvc.perform(post("/api/v1/analysis/execute").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString(reason)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"type\":\"BUFFER\",\"lon1\":126.98,\"lat1\":37.57,\"radiusMeters\":5}",
            "{\"type\":\"DISTANCE\",\"lon1\":126.98,\"lat1\":37.57,\"lon2\":127,\"lat2\":37.6,\"radiusMeters\":5}",
            "{\"type\":\"centroid\",\"lon1\":126.98,\"lat1\":37.57,\"lon2\":127,\"lat2\":37.6,\"geometry\":null}"})
    void whatTheOldAddressTookBeforeStillWorks(String body) throws Exception {
        mockMvc.perform(post("/api/v1/analysis/execute").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk());
    }

    /** 2 MB of JSON used to become 60 MB of objects before the answer was no. */
    @Test
    void theOldAddressSkipsAGeometryWithoutReadingIt() throws Exception {
        var request = json.readValue("{\"type\":\"DISTANCE\",\"lon1\":1,\"lat1\":2,\"geometry\":[{},[1,{\"a\":null}]],\"lon2\":3}", SpatialAnalysisService.AnalysisRequest.class);
        assertThat(request.geometry()).isTrue();
        assertThat(request.lon2()).isEqualTo(3);
        String body = "{\"type\":\"DISTANCE\",\"lon1\":126.98,\"lat1\":37.57,\"lon2\":127,\"lat2\":37.6,\"geometry\":[" + "{},".repeat(700_000) + "1]}";
        mockMvc.perform(post("/api/v1/analysis/execute").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("/openapi/v1/analysis")));
    }

    /** What is not one of the six types is neither kept nor repeated: 1,000 long ones used to fill the memory. */
    @Test
    void anUnknownTypeLeavesNothingBehind() throws Exception {
        String body = "{\"type\":\"" + "x".repeat(100_000) + "\",\"lon1\":126.98,\"lat1\":37.57}";
        String answer = mockMvc.perform(post("/api/v1/analysis/execute").header("X-Actor-Id", "unknown-type").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertThat(answer).hasSizeLessThan(500);
        assertThat(mockMvc.perform(get("/api/v1/analysis/history").header("X-Actor-Id", "unknown-type")).andReturn().getResponse().getContentAsString()).isEqualTo("[]");
        mockMvc.perform(post("/api/v1/analysis/execute").header("X-Actor-Id", "a".repeat(101)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"type\":\"BUFFER\",\"lon1\":126.98,\"lat1\":37.57}")).andExpect(status().isBadRequest());
    }

    @Test
    void theOldAddressAnswersWithWhatItDraws() throws Exception {
        for (int i = 0; i < 25; i++) {
            mockMvc.perform(post("/api/v1/analysis/execute").header("X-Actor-Id", "shape-test").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"type\":\"BUFFER\",\"lon1\":126.98,\"lat1\":37.57,\"radiusMeters\":1000}")).andExpect(status().isOk());
        }
        JsonNode history = json.readTree(mockMvc.perform(get("/api/v1/analysis/history").header("X-Actor-Id", "shape-test"))
                .andReturn().getResponse().getContentAsString());
        assertThat(history.size()).isEqualTo(20);
        JsonNode result = history.get(0).get("result");
        assertThat(ask("measure", "{\"geometry\":" + result.get("geojson") + "}").get("areaSqm").asDouble())
                .isCloseTo(result.get("areaSqm").asDouble(), within(0.06));
    }

    JsonNode ask(String address, String body) throws Exception {
        return json.readTree(send(address, body).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private ResultActions send(String address, String body) throws Exception {
        return mockMvc.perform(post("/openapi/v1/analysis/" + address).header("X-API-Key", "demo-spatial-key-2026")
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    static String polygon(String rings) {
        return "{\"type\":\"Polygon\",\"coordinates\":[" + rings + "]}";
    }

    static String circle(double lon, double lat, double radius, int corners) {
        StringBuilder ring = new StringBuilder();
        for (int i = 0; i <= corners; i++) {
            double angle = 2 * Math.PI * (i % corners) / corners;
            ring.append(i == 0 ? "[" : ",[").append(lon + radius * Math.cos(angle)).append(',').append(lat + radius * Math.sin(angle)).append(']');
        }
        return ring.toString();
    }

    /** Written without the library that is being tested. Edges count as inside. */
    private static boolean inside(JsonNode shape, double x, double y) {
        if ("MultiPolygon".equals(shape.get("type").asString())) {
            return shape.get("coordinates").valueStream().anyMatch(polygon -> insidePolygon(polygon, x, y));
        }
        return insidePolygon(shape.get("coordinates"), x, y);
    }

    private static boolean insidePolygon(JsonNode rings, double x, double y) {
        boolean inside = false;
        for (JsonNode ring : rings) {
            for (int i = 1; i < ring.size(); i++) {
                double x1 = ring.get(i - 1).get(0).asDouble(), y1 = ring.get(i - 1).get(1).asDouble();
                double x2 = ring.get(i).get(0).asDouble(), y2 = ring.get(i).get(1).asDouble();
                double side = (x2 - x1) * (y - y1) - (y2 - y1) * (x - x1);
                if (side == 0 && x >= Math.min(x1, x2) && x <= Math.max(x1, x2) && y >= Math.min(y1, y2) && y <= Math.max(y1, y2)) {
                    return true;
                }
                if (y1 > y != y2 > y && side > 0 == y2 > y1) {
                    inside = !inside;
                }
            }
        }
        return inside;
    }
}
