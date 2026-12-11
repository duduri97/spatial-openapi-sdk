package io.github.duduri97.spatial.sdk;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

@RestController
@RequestMapping("/api/v1/sdk")
public class SdkPackagingController {

    private final SdkZipBuilderService zipBuilderService;

    public SdkPackagingController(SdkZipBuilderService zipBuilderService) {
        this.zipBuilderService = zipBuilderService;
    }

    @GetMapping(value = "/download.zip", produces = "application/zip")
    public ResponseEntity<byte[]> downloadCustomizedSdk(
            @RequestParam(defaultValue = "http://localhost:8080") String origin,
            @RequestParam(defaultValue = "EPSG:5186") String crs,
            @RequestParam(defaultValue = "YOUR_API_KEY") String apiKey) throws IOException {
        byte[] zipBytes = zipBuilderService.buildCustomSdkZip(origin, crs, apiKey);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/zip"))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("spatial-map-sdk.zip").build().toString())
                .body(zipBytes);
    }
}
