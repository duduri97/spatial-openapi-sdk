package io.github.duduri97.spatial.gis;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:published-layers;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spatial.ratelimit.store=memory"
})
@AutoConfigureMockMvc
class PublishedLayerIntegrationTest {

    private static final String DEMO_KEY = "demo-spatial-key-2026";
    private static final String QA_ROUTE = "/api/v1/layers/";
    private static final String SDK_ROUTE = "/openapi/v1/published-layers/{layer}/geojson";
    private static final HttpServer QA = startQa();

    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void qaUrl(DynamicPropertyRegistry registry) {
        registry.add("spatial.qa.base-url", () -> "http://127.0.0.1:" + QA.getAddress().getPort());
    }

    @AfterAll
    static void stopQa() {
        QA.stop(0);
    }

    @Test
    void requiresAnApiKeyAndReturnsThePublishedFeatureCollectionWithVersion() throws Exception {
        mockMvc.perform(get(SDK_ROUTE, "equipment-safety-zones"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("API_KEY_MISSING"));

        mockMvc.perform(get(SDK_ROUTE, "equipment-safety-zones").header("X-API-Key", DEMO_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.versionId").value("00000000-0000-4000-8000-000000000001"))
                .andExpect(jsonPath("$.revision").value(1))
                .andExpect(jsonPath("$.type").value("FeatureCollection"))
                .andExpect(jsonPath("$.features[0].id").value("zone-01"));
    }

    @Test
    void distinguishesMissingLayersFromAnUnavailableQaService() throws Exception {
        mockMvc.perform(get(SDK_ROUTE, "unknown").header("X-API-Key", DEMO_KEY))
                .andExpect(status().isNotFound());

        mockMvc.perform(get(SDK_ROUTE, "unavailable").header("X-API-Key", DEMO_KEY))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("QA_UNAVAILABLE"));
    }

    private static HttpServer startQa() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(QA_ROUTE, PublishedLayerIntegrationTest::serveQa);
            server.start();
            return server;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static void serveQa(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            if (path.equals(QA_ROUTE + "unavailable/active")) {
                return; // Simulate an upstream disconnect before headers are sent.
            }
            if (!path.equals(QA_ROUTE + "equipment-safety-zones/active")) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            byte[] body = """
                    {
                      "versionId": "00000000-0000-4000-8000-000000000001",
                      "revision": 1,
                      "geojson": {
                        "type": "FeatureCollection",
                        "features": [{"type":"Feature","id":"zone-01","geometry":null,"properties":{}}]
                      }
                    }
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }
}
