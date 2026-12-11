package io.github.duduri97.spatial.sdk;

import io.github.duduri97.spatial.security.SecurityGuardrails;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Builds an air-gapped / offline-ready customized JavaScript Map SDK bundle (.zip)
 * pre-configured with caller origin, default CRS, and API key header template.
 */
@Service
public class SdkZipBuilderService {

    private static final Set<String> SUPPORTED_CRS = Set.of("EPSG:4326", "EPSG:3857", "EPSG:5179", "EPSG:5186");

    public byte[] buildCustomSdkZip(String rawOrigin, String rawCrs, String rawKeyPlaceholder) throws IOException {
        String origin = sanitizeOrigin(rawOrigin);
        String crs = SUPPORTED_CRS.contains(rawCrs) ? rawCrs : "EPSG:5186";
        String apiKey = SecurityGuardrails.stripCrlf(rawKeyPlaceholder == null || rawKeyPlaceholder.isBlank()
                ? "YOUR_API_KEY"
                : rawKeyPlaceholder);

        String jsSdk = """
                // Spatial OpenAPI Lightweight JS SDK (Offline / Air-Gap Ready)
                export class SpatialMapClient {
                  constructor(options = {}) {
                    this.baseUrl = (options.baseUrl || '%s').replace(/\\/+$/, '');
                    this.apiKey = options.apiKey || '%s';
                    this.defaultCrs = options.crs || '%s';
                  }
                  async transform(x, y, fromCrs = 'EPSG:4326', toCrs = this.defaultCrs) {
                    const url = `${this.baseUrl}/openapi/v1/transform?x=${encodeURIComponent(x)}&y=${encodeURIComponent(y)}&from=${encodeURIComponent(fromCrs)}&to=${encodeURIComponent(toCrs)}`;
                    const res = await fetch(url, { headers: { 'X-API-Key': this.apiKey } });
                    if (!res.ok) throw new Error(`HTTP ${res.status}`);
                    return res.json();
                  }
                  async fetchFeatures(collection = 'spatial_features', crs = this.defaultCrs) {
                    const url = `${this.baseUrl}/openapi/ogc/collections/${encodeURIComponent(collection)}/items?crs=${encodeURIComponent(crs)}`;
                    const res = await fetch(url, { headers: { 'X-API-Key': this.apiKey } });
                    if (!res.ok) throw new Error(`HTTP ${res.status}`);
                    return res.json();
                  }
                }
                """.formatted(jsEscape(origin), jsEscape(apiKey), crs);

        String sampleHtml = """
                <!doctype html>
                <html lang="en">
                <head><meta charset="utf-8"><title>Spatial SDK Quickstart (%s)</title></head>
                <body>
                  <h1>Spatial OpenAPI SDK Quickstart</h1>
                  <pre id="out">Loading...</pre>
                  <script type="module">
                    import { SpatialMapClient } from './spatial-sdk.js';
                    const client = new SpatialMapClient();
                    client.transform(126.9780, 37.5665, 'EPSG:4326', '%s')
                      .then(r => { document.getElementById('out').textContent = JSON.stringify(r, null, 2); })
                      .catch(e => { document.getElementById('out').textContent = 'Error: ' + e.message; });
                  </script>
                </body>
                </html>
                """.formatted(crs, crs);

        String readme = """
                Spatial OpenAPI Customized Map SDK Bundle
                =========================================
                Base URL    : %s
                Default CRS : %s

                Files:
                - spatial-sdk.js : Zero-dependency ES module client (air-gapped compatible)
                - index.html     : Runnable browser quickstart example
                """.formatted(origin, crs);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            addEntry(zos, "spatial-sdk.js", jsSdk);
            addEntry(zos, "index.html", sampleHtml);
            addEntry(zos, "README.txt", readme);
        }
        return baos.toByteArray();
    }

    private static void addEntry(ZipOutputStream zos, String name, String content) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }

    private static String sanitizeOrigin(String raw) {
        String cleaned = SecurityGuardrails.stripCrlf(raw);
        if (cleaned.startsWith("https://") || cleaned.startsWith("http://localhost") || cleaned.startsWith("http://127.0.0.1")) {
            return cleaned;
        }
        return "http://localhost:8080";
    }

    private static String jsEscape(String s) {
        return s.replace("\\", "\\\\").replace("'", "\\'");
    }
}
