package io.github.duduri97.spatial.gis;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Runs on whichever database the active profile brings: H2, PostgreSQL, or PostGIS (see PostgisFeatureQueryTest). */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FeatureQueryTest {

    private static final String KEY = "demo-spatial-key-2026";
    private static final String LAYER = "QUERYTEST";
    private static final String ITEMS = "/openapi/ogc/collections/spatial-features/items";
    /** Five chunks of an export and a bit, and 200 times this is over the export limit. */
    private static final int ROWS = 10_050;

    private record Point(long id, double lon, double lat) {
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private DataSource dataSource;
    @Autowired
    private ObjectMapper json;
    @Autowired
    private CoordinateTransformService transform;
    @Autowired
    private SpatialOpenApiController api;

    private List<Point> points;

    @BeforeAll
    void seed() {
        clean();
        Random random = new Random(42);
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < ROWS; i++) {
            rows.add(new Object[]{LAYER, "Q-" + i, 126.6 + random.nextDouble() * 0.8, 37.2 + random.nextDouble() * 0.7});
        }
        jdbc.batchUpdate("INSERT INTO spatial_features (layer_code, name, category, longitude, latitude, elevation) VALUES (?, ?, 'TEST', ?, ?, 1)", rows);
        points = jdbc.query("SELECT id, longitude, latitude FROM spatial_features WHERE layer_code = ? ORDER BY id",
                (rs, i) -> new Point(rs.getLong(1), rs.getDouble(2), rs.getDouble(3)), LAYER);
    }

    @AfterAll
    void clean() {
        jdbc.update("DELETE FROM spatial_features WHERE layer_code = ?", LAYER);
    }

    @Test
    void nextLinksKeepTheFiltersAndGiveEveryRowOnce() throws Exception {
        List<Long> expected = points.stream()
                .filter(p -> p.lon() >= 126.9 && p.lon() <= 127.0 && p.lat() >= 37.5 && p.lat() <= 37.6).map(Point::id).toList();
        assertThat(expected).hasSizeGreaterThan(120);

        JsonNode first = read(get(ITEMS).param("layer", LAYER).param("bbox", "126.9,37.5,127.0,37.6").param("limit", "50"));
        assertThat(first.get("numberMatched").asInt()).isEqualTo(expected.size());
        assertThat(walk(first)).isEqualTo(expected);
    }

    @Test
    void nextLinksKeepABoxInAnotherCrs() throws Exception {
        var low = transform.transform(126.9, 37.5, "EPSG:4326", "EPSG:5179");
        var high = transform.transform(127.0, 37.6, "EPSG:4326", "EPSG:5179");
        JsonNode first = read(get(ITEMS).param("layer", LAYER).param("limit", "50").param("crs", "EPSG:5186")
                .param("bbox", low.x() + "," + low.y() + "," + high.x() + "," + high.y())
                .param("bbox-crs", "http://www.opengis.net/def/crs/EPSG/0/5179"));
        List<Long> ids = walk(first);
        assertThat(ids).hasSize(first.get("numberMatched").asInt()).doesNotHaveDuplicates().hasSizeGreaterThan(120);
    }

    @Test
    void onlyTheFirstPageIsCounted() throws Exception {
        JsonNode later = read(get(ITEMS).param("layer", LAYER).param("after", String.valueOf(points.getFirst().id())).param("limit", "2"));
        assertThat(later.has("numberMatched")).isFalse();
        assertThat(ids(later)).containsExactly(points.get(1).id(), points.get(2).id());
    }

    @Test
    void offsetStillWorks() throws Exception {
        JsonNode page = read(get(ITEMS).param("layer", LAYER).param("offset", "100").param("limit", "3"));
        assertThat(page.get("numberMatched").asInt()).isEqualTo(ROWS);
        assertThat(ids(page)).isEqualTo(points.subList(100, 103).stream().map(Point::id).toList());
        JsonNode end = read(get(ITEMS).param("layer", LAYER).param("offset", String.valueOf(ROWS)));
        assertThat(ids(end)).isEmpty();
        assertThat(next(end)).isNull();
    }

    @Test
    void safetyZonePagesKeepTheirBox() throws Exception {
        String zones = "/openapi/ogc/collections/equipment-safety-zones/items";
        JsonNode first = read(get(zones).param("limit", "1").param("bbox", "124,33,132,39"));
        assertThat(first.get("numberMatched").asInt()).isGreaterThan(1);
        assertThat(walk(first, "/id")).hasSize(first.get("numberMatched").asInt()).doesNotHaveDuplicates();
        assertThat(next(read(get(zones).param("limit", "1").param("bbox", "124,33,132,39")))).contains("offset=1", "bbox=");
        mockMvc.perform(get(zones).param("after", "1").header("X-API-Key", KEY)).andExpect(status().isBadRequest());
    }

    @Test
    void rejectsAfterTogetherWithOffset() throws Exception {
        mockMvc.perform(get(ITEMS).param("after", "1").param("offset", "0").header("X-API-Key", KEY))
                .andExpect(status().isBadRequest());
    }

    @Test
    void geoJsonIsCutAndSaysSo() throws Exception {
        String url = "/openapi/v1/features/geojson";
        JsonNode standard = read(get(url).param("layer", LAYER));
        assertThat(standard.get("count").asInt()).isEqualTo(1000);
        assertThat(standard.get("truncated").asBoolean()).isTrue();
        assertThat(read(get(url).param("layer", LAYER).param("limit", "999999")).get("count").asInt()).isEqualTo(5000);
        assertThat(read(get(url).param("layer", "LANDMARK")).get("truncated").asBoolean()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"126.98,37.55,500,1000", "126.98,37.55,3000,1000", "126.98,37.55,3000,7", "127.2,37.8,50000,1000", "129,35,3000,10"})
    void nearbyGivesTheSameAsCheckingEveryPoint(double lon, double lat, double radius, int limit) throws Exception {
        List<Point> all = points.stream().filter(p -> distance(lon, lat, p) <= radius)
                .sorted(Comparator.comparingDouble(p -> distance(lon, lat, p))).toList();

        JsonNode found = read(get("/openapi/v1/features/nearby").param("layer", LAYER).param("lon", "" + lon).param("lat", "" + lat)
                .param("radiusMeters", "" + radius).param("limit", "" + limit));

        assertThat(ids(found)).isEqualTo(all.stream().limit(limit).map(Point::id).toList());
        assertThat(found.get("truncated").asBoolean()).isEqualTo(all.size() > limit);
    }

    @ParameterizedTest
    @CsvSource({"127,37,NaN", "127,37,50001", "181,37,100", "127,NaN,100"})
    void nearbyRejectsPlacesThatDoNotExist(String lon, String lat, String radius) throws Exception {
        mockMvc.perform(get("/openapi/v1/features/nearby").param("lon", lon).param("lat", lat).param("radiusMeters", radius)
                .header("X-API-Key", KEY)).andExpect(status().isBadRequest());
    }

    @Test
    void exportGivesEveryRowOnceAndHoldsNoConnectionWhileSending() throws Exception {
        var pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger held = new AtomicInteger();
        ByteArrayOutputStream out = new ByteArrayOutputStream() {
            @Override
            public synchronized void write(byte[] b, int off, int len) {
                writes.incrementAndGet();
                held.addAndGet(pool.getActiveConnections());
                super.write(b, off, len);
            }
        };
        api.exportFeaturesStream("ndjson", LAYER, "test", 1).getBody().writeTo(out);

        List<Long> ids = out.toString(StandardCharsets.UTF_8).lines().map(line -> json.readTree(line).get("id").asLong()).toList();
        assertThat(ids).isEqualTo(points.stream().map(Point::id).toList());
        assertThat(writes.get()).isGreaterThan(5);
        // The usage counter may take one for a moment, but nobody holds one from the first write to the last.
        assertThat(held.get()).isLessThan(writes.get());
    }

    @Test
    void anEmptyCsvStillHasItsHeader() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        api.exportFeaturesStream("csv", "NOSUCHLAYER", "test", 1).getBody().writeTo(out);
        assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo("\uFEFFid,layerCode,name,category,longitude,latitude,elevation\r\n");
    }

    @Test
    void exportRefusesMoreRowsThanAllowed() throws Exception {
        mockMvc.perform(get("/openapi/v1/features/export").param("layer", LAYER).param("repeatMultiplier", "200").header("X-API-Key", KEY))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
    }

    private double distance(double lon, double lat, Point p) {
        return transform.haversineMeters(lon, lat, p.lon(), p.lat());
    }

    private List<Long> walk(JsonNode page) throws Exception {
        return walk(page, "/id").stream().map(Long::valueOf).toList();
    }

    private List<String> walk(JsonNode page, String what) throws Exception {
        List<String> seen = new ArrayList<>();
        while (true) {
            page.get("features").forEach(f -> seen.add(f.at(what).asString()));
            assertThat(seen).hasSizeLessThanOrEqualTo(ROWS);
            String link = next(page);
            if (link == null) {
                return seen;
            }
            page = read(get(URI.create(link)));
            assertThat(page.get("features")).isNotEmpty();
        }
    }

    private JsonNode read(MockHttpServletRequestBuilder request) throws Exception {
        return json.readTree(mockMvc.perform(request.header("X-API-Key", KEY)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static List<Long> ids(JsonNode page) {
        return StreamSupport.stream(page.get("features").spliterator(), false).map(f -> f.get("id").asLong()).toList();
    }

    private static String next(JsonNode page) {
        return StreamSupport.stream(page.get("links").spliterator(), false)
                .filter(l -> "next".equals(l.get("rel").asString())).map(l -> l.get("href").asString()).findFirst().orElse(null);
    }
}
