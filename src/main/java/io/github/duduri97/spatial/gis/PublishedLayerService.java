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
}
