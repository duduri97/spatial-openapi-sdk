package io.github.duduri97.spatial.gis;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;

import java.util.Map;

@RestController
@RequestMapping("/openapi/v1/published-layers")
class PublishedLayerController {

    private final PublishedLayerService service;

    PublishedLayerController(PublishedLayerService service) {
        this.service = service;
    }

    @GetMapping(path = "/{layer}/geojson", produces = "application/geo+json")
    ResponseEntity<Map<String, Object>> geojson(@PathVariable String layer) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.getPublishedLayer(layer));
    }

    @ExceptionHandler(RestClientException.class)
    ResponseEntity<Map<String, String>> unavailable() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .cacheControl(CacheControl.noStore())
                .body(Map.of("code", "QA_UNAVAILABLE", "message", "The active QA layer is temporarily unavailable."));
    }
}
