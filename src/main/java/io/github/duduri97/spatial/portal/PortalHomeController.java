package io.github.duduri97.spatial.portal;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Clean-room Spatial Portal Home API providing:
 * - Instant layer/dataset autocomplete suggestions (`/suggest`)
 * - Category-level dataset counts with Fail-Closed access filtering (`/categories`)
 * - Featured geospatial layer preview metadata for floating modal rendering (`/featured-layers`)
 */
@RestController
@RequestMapping("/api/v1/portal")
public class PortalHomeController {

    public record LayerCatalogItem(
            String id,
            String name,
            String category,
            String crs,
            int featureCount,
            String accessGrade,
            String demoUrl,
            List<String> tags
    ) {
    }

    private static final List<LayerCatalogItem> CATALOG = List.of(
            new LayerCatalogItem("layer-subsurface", "지하 매설관로 6종 단면 (상수·가스·전력·통신)", "지하시설물", "EPSG:5186", 480, "PUBLIC",
                    "https://duduri97.github.io/realtime-3d-twin/#preset=subsurface", List.of("지하관로", "EPSG:5186", "3D", "단면")),
            new LayerCatalogItem("layer-parallel-trench", "평행 근접굴착 복도 버퍼 (denom == 0)", "지하시설물", "EPSG:5186", 120, "PUBLIC",
                    "https://duduri97.github.io/realtime-3d-twin/#preset=parallel", List.of("평행굴착", "버퍼", "안전이격")),
            new LayerCatalogItem("layer-safety-zones", "설비 안전구역 PostGIS 위상 검수 레이어", "위상·품질", "EPSG:4326", 64, "PUBLIC",
                    "https://duduri97.github.io/spatial-data-qa/", List.of("PostGIS", "ST_MakeValid", "GeoJSON", "위상")),
            new LayerCatalogItem("layer-mvt-facilities", "도시 설비 10,000노드 MVT v2.1 벡터 타일", "도시기본", "EPSG:3857", 10000, "PUBLIC",
                    "https://duduri97.github.io/realtime-3d-twin/#preset=replay", List.of("MVT", "10000대", "리플레이", "WebWorker")),
            new LayerCatalogItem("layer-korean-crs", "한국 표준 좌표계 변환셋 (4326/5179/5186/3857)", "좌표·변환", "EPSG:5179", 4, "PUBLIC",
                    "https://duduri97.github.io/spatial-data-qa/#crs-tools", List.of("EPSG:5179", "EPSG:5186", "좌표변환", "WKT")),
            new LayerCatalogItem("layer-classified-grid", "비공개 내부 인프라 기준망", "보안·제한", "EPSG:5186", 18, "PRIVATE",
                    "", List.of("비공개", "제한"))
    );

    @GetMapping("/suggest")
    public List<Map<String, Object>> suggest(
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "false") boolean includeRestricted) {
        String needle = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        return CATALOG.stream()
                .filter(item -> includeRestricted || "PUBLIC".equals(item.accessGrade()))
                .filter(item -> needle.isEmpty()
                        || item.name().toLowerCase(Locale.ROOT).contains(needle)
                        || item.category().toLowerCase(Locale.ROOT).contains(needle)
                        || item.crs().toLowerCase(Locale.ROOT).contains(needle)
                        || item.tags().stream().anyMatch(t -> t.toLowerCase(Locale.ROOT).contains(needle)))
                .limit(8)
                .map(item -> Map.<String, Object>of(
                        "id", item.id(),
                        "name", item.name(),
                        "category", item.category(),
                        "crs", item.crs(),
                        "demoUrl", item.demoUrl()
                ))
                .toList();
    }

    @GetMapping("/categories")
    public Map<String, Object> categories(@RequestParam(defaultValue = "false") boolean simulateAuthError) {
        if (simulateAuthError) {
            // Fail-Closed: never leak counts when permission provider fails
            return Map.of("status", "FAIL_CLOSED", "categories", List.of());
        }
        Map<String, Long> grouped = CATALOG.stream()
                .filter(item -> "PUBLIC".equals(item.accessGrade()))
                .collect(java.util.stream.Collectors.groupingBy(LayerCatalogItem::category, java.util.LinkedHashMap::new, java.util.stream.Collectors.counting()));
        List<Map<String, Object>> list = grouped.entrySet().stream()
                .map(e -> Map.<String, Object>of("category", e.getKey(), "count", e.getValue()))
                .toList();
        return Map.of("status", "OK", "categories", list);
    }

    @GetMapping("/featured-layers")
    public List<LayerCatalogItem> featuredLayers() {
        return CATALOG.stream()
                .filter(item -> "PUBLIC".equals(item.accessGrade()))
                .toList();
    }
}
