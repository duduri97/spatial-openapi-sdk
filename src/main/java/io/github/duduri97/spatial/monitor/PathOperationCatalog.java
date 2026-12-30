package io.github.duduri97.spatial.monitor;

import java.util.List;
import java.util.Map;

/**
 * Maps raw HTTP paths to human-readable operation names & categories — even when requests are rejected
 * early at the auth/quota filter layer (401/403/429) before reaching a Spring MVC controller.
 */
public final class PathOperationCatalog {

    public record OperationMeta(String operationName, String domainCategory) {}

    private static final List<Map.Entry<String, OperationMeta>> PREFIX_RULES = List.of(
            Map.entry("/openapi/ogc/collections/", new OperationMeta("OGC API Features 표준 피처 조회", "OGC_FEATURES")),
            Map.entry("/openapi/ogc", new OperationMeta("OGC API Features 메타·적합성 조회", "OGC_FEATURES")),
            Map.entry("/openapi/v1/published-layers/", new OperationMeta("발행 안전구역 레이어 조회", "QA_LAYER")),
            Map.entry("/openapi/v1/subsurface/cross-section", new OperationMeta("지하시설물 종단면·이격 분석", "SUBSURFACE_GIS")),
            Map.entry("/openapi/v1/subsurface/corridors", new OperationMeta("지하 매설관로 카탈로그 조회", "SUBSURFACE_GIS")),
            Map.entry("/openapi/v1/transform/local-origin", new OperationMeta("3D 로컬 원점(RTC) 정밀 변환", "SPATIAL_API")),
            Map.entry("/openapi/v1/transform", new OperationMeta("좌표계 변환 (CRS Transform)", "SPATIAL_API")),
            Map.entry("/openapi/v1/features/export", new OperationMeta("대용량 공간피처 스트리밍 내보내기", "SPATIAL_EXPORT")),
            Map.entry("/openapi/v1/features/nearby", new OperationMeta("반경 공간피처 검색", "SPATIAL_API")),
            Map.entry("/openapi/v1/features/geojson", new OperationMeta("레이어 GeoJSON 조회", "SPATIAL_API")),
            Map.entry("/openapi/v1/analysis/", new OperationMeta("도형 분석 (넓이·버퍼·겹침·구역 안 피처)", "SPATIAL_API")),
            Map.entry("/openapi/v1/layers", new OperationMeta("공간 레이어 카탈로그 조회", "SPATIAL_API")),
            Map.entry("/geoserver/spatial/wms", new OperationMeta("OGC WMS 2D 지도 타일/피처", "WMS_MAP")),
            Map.entry("/api/v1/layers/", new OperationMeta("QA 레이어 배포 캐시 무효화 웹훅", "QA_LAYER")),
            Map.entry("/api/v1/wms/cache-stats", new OperationMeta("WMS 타일 캐시 히트율 조회", "WMS_MAP")),
            Map.entry("/api/v1/keys/apply", new OperationMeta("OpenAPI 인증키 발급 신청", "AUTH_ADMIN")),
            Map.entry("/api/v1/keys/", new OperationMeta("OpenAPI 인증키 승인·회수", "AUTH_ADMIN")),
            Map.entry("/api/v1/monitor/beacon", new OperationMeta("사용자 화면 활동 비콘 수집", "USER_TELEMETRY"))
    );

    private PathOperationCatalog() {
    }

    public static OperationMeta resolve(String path) {
        if (path == null || path.isBlank()) {
            return new OperationMeta("미분류 요청", "OTHER");
        }
        for (var entry : PREFIX_RULES) {
            if (path.startsWith(entry.getKey())) {
                return entry.getValue();
            }
        }
        return new OperationMeta("기타 플랫폼 API", "OPERATIONS");
    }
}
