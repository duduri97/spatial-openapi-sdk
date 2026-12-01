package io.github.duduri97.spatial.gis;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.regex.Pattern;

@Service
class PublishedLayerService {

    private static final Pattern LAYER_CODE = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private final RestClient qa;

    PublishedLayerService(@Value("${spatial.qa.base-url:}") String baseUrl) {
        if (baseUrl.isBlank()) {
            qa = null;
            return;
        }

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(1))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(httpClient);
        requests.setReadTimeout(Duration.ofSeconds(2));
        qa = RestClient.builder().baseUrl(baseUrl).requestFactory(requests).build();
    }

    Map<String, Object> getPublishedLayer(String layer) {
        if (layer.length() > 64 || !LAYER_CODE.matcher(layer).matches()) {
            throw new IllegalArgumentException("Invalid published layer code.");
        }
        if (qa == null) {
            if ("equipment-safety-zones".equals(layer)) {
                return defaultSafetyZoneSnapshot();
            }
            throw new NoSuchElementException("Published layer integration is disabled.");
        }

        JsonNode snapshot;
        try {
            snapshot = qa.get().uri("/api/v1/layers/{layer}/active", layer).retrieve().body(JsonNode.class);
        } catch (HttpClientErrorException.NotFound ex) {
            throw new NoSuchElementException("No active version for this layer.");
        }
        if (snapshot == null || !snapshot.path("versionId").isTextual()
                || snapshot.path("versionId").asString().isBlank()
                || !snapshot.path("revision").isIntegralNumber()
                || !"FeatureCollection".equals(snapshot.path("geojson").path("type").asString())
                || !snapshot.path("geojson").path("features").isArray()) {
            throw new RestClientException("The QA service returned an invalid snapshot.");
        }

        return Map.of(
                "type", "FeatureCollection",
                "features", snapshot.path("geojson").path("features"),
                "versionId", snapshot.path("versionId").asString(),
                "revision", snapshot.path("revision").longValue()
        );
    }

    private Map<String, Object> defaultSafetyZoneSnapshot() {
        var zone1 = Map.of(
                "type", "Feature",
                "id", "zone-01",
                "properties", Map.of("name", "North Cleanroom Safety Zone"),
                "geometry", Map.of(
                        "type", "Polygon",
                        "coordinates", java.util.List.of(java.util.List.of(
                                java.util.List.of(126.9745, 37.5665),
                                java.util.List.of(126.9785, 37.5665),
                                java.util.List.of(126.9785, 37.5692),
                                java.util.List.of(126.9745, 37.5692),
                                java.util.List.of(126.9745, 37.5665)
                        ))
                )
        );
        var zone2 = Map.of(
                "type", "Feature",
                "id", "zone-02",
                "properties", Map.of("name", "South Core Safety Zone"),
                "geometry", Map.of(
                        "type", "Polygon",
                        "coordinates", java.util.List.of(java.util.List.of(
                                java.util.List.of(126.9775, 37.5638),
                                java.util.List.of(126.9815, 37.5638),
                                java.util.List.of(126.9815, 37.5662),
                                java.util.List.of(126.9775, 37.5662),
                                java.util.List.of(126.9775, 37.5638)
                        ))
                )
        );
        return Map.of(
                "type", "FeatureCollection",
                "features", java.util.List.of(zone1, zone2),
                "versionId", "00000000-0000-4000-8000-000000000001",
                "revision", 1L
        );
    }
}
