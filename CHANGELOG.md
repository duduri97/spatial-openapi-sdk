# Changelog

All notable changes to `spatial-openapi-sdk` will be documented in this file.

## [Unreleased]

### Added

- Optional read-only client for active spatial-data QA layers, with version metadata and the existing API-key quota.

## [1.2.0] - 2026-12-01

### Added
- `TokenBucketRateLimiter`: bounded per-API-key token bucket burst protection (`429 RATE_LIMIT_EXCEEDED` + `Retry-After` header).
- Lock-free atomic delta accumulator & rollback-safe `O(1)` batch DB flush in `ApiUsageMetricsService` (eliminating per-request `synchronized` DB I/O).
- `EPSG:5186` (Korea 2000 Central Belt 2010) coordinate transformation support alongside `4326`, `3857`, and `5179`.
- Zero-config seeded safety-zone fallback in `PublishedLayerService` and `mount2DMap()` helper in `SpatialMapSDK`.

## [1.1.0] - 2026-11-30

### Added
- `RequestCorrelationFilter`: strict `X-Request-Id` allowlist validation (`^[A-Za-z0-9._:-]{1,64}$`), MDC binding, and response header echo.
- `ActivityMonitorService` & `/api/v1/monitor/**`: bounded-cardinality operational telemetry & security block console, idempotent browser beacon ingestion (`PAGE_VIEW`, `CLICK`, `DWELL`, `EXPORT`), `PathOperationCatalog` route humanizer for `401/403/429` blocks, and PII/credential-masked error clustering.
- `PublishedLayerController` & `PublishedLayerService` for versioned GeoJSON layer snapshots.

## [1.0.0] - 2026-11-26

### Added
- API Key lifecycle (`PENDING → APPROVED → REVOKED`) and daily quota rate-limiting filter (`ApiKeyAuthFilter`).
- Daily rollup usage metrics (`ApiUsageMetricsService`) reducing verbose per-request log storage overhead.
- Pure-Java coordinate transformation engine supporting `EPSG:4326` (WGS84), `EPSG:3857` (Web Mercator), and `EPSG:5179` (Korea 2000 / UTM-K).
- GeoJSON bounding-box query and two-stage Haversine nearby radius search OpenAPI endpoints.
- Built-in OGC WMS 1.3.0 compatible raster map endpoint (`/geoserver/spatial/wms`) + Docker GeoServer auto-publishing script (`scripts/publish-geoserver.ps1`).
- Lightweight `SpatialMapSDK` JavaScript client, OpenLayers demo page, JUnit 5 + JaCoCo CI pipeline, and Dual-Mode CORS integration with `realtime-3d-twin`.
