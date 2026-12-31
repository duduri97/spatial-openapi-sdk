# Changelog

All notable changes to `spatial-openapi-sdk` will be documented in this file.

## [Unreleased]

### Added
- **PostGIS vector tiles** at `GET /tiles/v2/{z}/{x}/{y}.mvt` (profile `postgis`): GiST lookup and `ST_AsMVT` from zoom 13, a pre-aggregated overview table up to zoom 12.
- Reproducible benchmark on 1,000,000 synthetic points ([results](docs/POSTGIS_TILE_BENCHMARK.md)), run by the `PostGIS tile benchmark` workflow.

- **Shape analysis** on GeoJSON: `POST /openapi/v1/analysis/measure`, `/buffer`, `/overlay` and `/features-within`, also in the JS SDK (`measure`, `buffer`, `overlay`, `findWithin`). Calculated with JTS on a plane around the shape itself, compared with PostGIS in the tests.
- Draw an area on the demo map to see its size and the number of points inside. The demo page fits narrow screens.
- Benchmark of map pictures, clicks and old tiles on 1,000,000 points ([results](docs/MAP_PICTURE_BENCHMARK.md)).
- Benchmark of three ways to count the points in a polygon ([results](docs/ANALYSIS_BENCHMARK.md)).
- Feature query benchmark on 1,000,000 points, before and after ([results](docs/FEATURE_QUERY_BENCHMARK.md)).

### Changed
- OGC items, GeoJSON, nearby and export read a bounded number of rows instead of loading every match.
- OGC `next` links continue after the last id (`after`). `offset` still works. `numberMatched` is left out on `after` pages.
- `GET /openapi/v1/features/geojson` returns 1,000 features by default (`limit` up to 5,000) and `nearby` the nearest 100 (up to 1,000). Both say `truncated` when there was more.
- Nearby search walks a `geography` GiST index with the `postgis` profile.
- Exports are read in chunks of 2,000 rows without holding a connection, at most 2,000,000 rows and 8 at a time (`503` with `Retry-After` beyond that).
- Longitude and latitude from coordinate transforms have 8 decimals instead of 6.
- `POST /api/v1/analysis/execute` answers `400` where it used to make something up or calculate nonsense: a missing second position, coordinates outside the world, a `geometry` (it was ignored), `AREA_LENGTH` and `BBOX_CLIP` over 100 km. `BUFFER` reports the area of the polygon it returns, 2.8% less than before.
- WMS pictures with more than 2,000 features show one dot for each small cell, larger the more features it holds, instead of drawing every feature. Names appear up to 300 features, and only where they cover nothing.
- WMS draws at most 4 pictures at a time. Who waits over 10 seconds gets `503` with `MAP_BUSY` and `Retry-After`. The picture cache is limited to 64 MB as well as 128 pictures.
- `GetFeatureInfo` returns the feature whose symbol is under the pixel (12 pixels around it). It used to return anything within 2.5 km.
- `/tiles/v1` holds counts per cell (`spatial_features_overview`, like the wide tiles of `/tiles/v2`) when a tile has more than 20,000 features. `spatial.tiles.v1.max-features` changes the number. At most 4 tiles are built at a time (`spatial.tiles.v1.max-concurrent`), then `503` with `MAP_BUSY`.
- Analysis history keeps the last 20 per caller and 1,000 in total. A busy server answers `429` or `503` with `ANALYSIS_BUSY` and `Retry-After`.

### Fixed
- WMS drew features away from where they are, because it spread longitude and latitude evenly over the picture: up to 427 m on a picture 100 km wide in EPSG:5179, and 1 to 3 km at 300 km.
- `GetFeatureInfo` ignored `LAYERS` and `QUERY_LAYERS`.
- `LAYERS` with several layers answers `400` instead of an empty picture.
- `LAYERS=ALL` gave an empty picture, which was then kept and given to everyone who asked for the same view.
- Answers such as `400`, `429` and `503` became `500` for a client that accepts only pictures.
- `Server-Timing` counted the time to wrap a connection both as waiting and as holding.
- When several people asked for the same slow picture, all but the first got `500` after 5 seconds. Up to 50 now wait 15 seconds, then get the picture from before if there is one, or `429` or `503`.
- OGC `next` links lost `bbox` and `layer`, so later pages answered a different question.
- Downloads longer than 30 seconds were cut off after a `200`.
- Coordinate tests expected values up to 36 m off and tolerated 50-60 m. Now 1 mm (1 cm for Ulleung and Dokdo), also checked against PostGIS.
- Docs: API keys are stored as SHA-256 hashes, not encrypted. Request coalescing is asserted for 24 callers, not 32.

## [2.0.0] - 2026-12-03

### Added
- **Unified Authentication Engine (`ID/PW` · `SSO` · `Email OTP`) & PII Cryptography** (`AuthCryptoService`, `AuthAccount`, `OtpChallenge`, `SsoReplayNonce`, `UnifiedAuthService`, `UnifiedAuthController`):
  - Single canonical `auth_accounts` ledger binding `loginId`, `ssoSubject`, and `emailBlindIndex` with strict cryptographic separation: **AES-256-GCM (AEAD, random 96-bit IV, `v1:k1:...`)** for reversible PII, dedicated-key **HMAC-SHA256 Blind Index** for `O(1)` unique encrypted email lookup, and **PBKDF2WithHmacSHA256 (120k iter, 72B ceiling, dummy-hash timing equalization)** for passwords.
  - ID/PW 5-failure lockout + anti-enumeration LRU shadow failure counter + forced password rotation; SSO HMAC assertion exchange + single-use `auth_sso_nonces` PK replay rejection (`409`); scoped HMAC 6-digit Email OTP with 60s cooldown, 5/hr quota, 5-min TTL, and atomic single-use consumption.
  - Live PII ciphertext IV rotation & crypto-audit inspector (`/api/auth/crypto-inspector`) + SSE security event broadcast.

## [1.8.0] - 2026-12-03

### Added
- **Self-Healing Master-Data Reconciliation Scheduler & Blast-Radius Circuit Breakers** (`FacilityReconciliationPlanner`, `FacilityReconciliationService`, `FacilityReconciliationScheduler`, `FacilityReconciliationController`):
  - Zero-I/O pure-function diff planner emitting `REGISTER`, `UPDATE`, `STOP`, `RESTORE`, and watermark-only `TOUCH` transitions with PII-masked (`***`) truncated audit diffs.
  - Two-stage snapshot orchestrator (`STAGE_1_ZONE_CATALOG` → `STAGE_2_EQUIPMENT_CATALOG`, short-circuiting Stage 2 on Stage 1 halt), default `dryRun=true` audit mode, and opt-in `@Scheduled` cron (`@ConditionalOnProperty`).
  - Automatic blast-radius circuit breakers (`EMPTY_SOURCE_HALT` and `MASS_DEACTIVATION_HALT` when `STOP >= 5` and `> 20%`) with live SSE status broadcast (`RECONCILE_COMPLETED` / `RECONCILE_HALTED`).

## [1.7.0] - 2026-12-02

### Added
- **Mapbox Vector Tiles (`MVT v2.1 .pbf`) Encoder & WMS Bandwidth Benchmark** (`MvtVectorTileEncoder`, `MvtVectorTileController`): pure-Java Protobuf MVT encoder serving both `spatial_features` (`POINT`) and `subsurface_corridors` (`LINESTRING`) at `GET /tiles/v1/{z}/{x}/{y}.mvt`, plus `GET /api/v1/tiles/compare-bandwidth` quantifying live 512×512 PNG WMS vs `.mvt` payload reduction (`~85-95%`).
- **Zero-Polling `SSE` (`Last-Event-ID` Replay)** (`RealtimeEventStreamService`, `RealtimeEventStreamController`): `GET /api/v1/stream/events` with bounded 256-entry ring buffer, exact missed-event replay on reconnect, and live broadcast trigger (`POST /api/v1/stream/publish`).
- **Actuator & Micrometer Prometheus Observability** (`SpatialMetricsRegistrar`, `/actuator/prometheus`): exports live domain gauges (`spatial_wms_singleflight_coalesced`, `spatial_mvt_tiles_served`, `spatial_sse_active_subscribers`, `spatial_sse_events_replayed`).

## [1.6.0] - 2026-12-02

### Added
- **WMS `Singleflight` Cache-Stampede Coalescer & Layer-Scoped Epoch Invalidation** (`WmsTileCacheService`, `WmsImageController`, `LayerCacheWebhookController`): coalesces concurrent misses on the same tile onto a single DB/Java2D render (`X-Tile-Cache: COALESCED_HIT`) and scopes invalidations to the affected layer (`0%` eviction on unrelated layers).
- **Parallel Trench Corridor Buffer Intrusion Analysis** (`SubsurfaceCorridorService`): computes `EPSG:5186` segment-to-segment lateral clearance and longitudinal overlap spans (`trenchHalfWidthMeters`), eliminating the `denom == 0` parallel-pipe blind spot.
- **OpenAPI 3.0 POST RequestBody Schemas & Zero Compiler Warnings**: added JSON request body examples across `POST` endpoints in `/v3/api-docs` and migrated deprecated Jackson 2 calls to Jackson 3 `isString()` / `asString()`.

## [1.5.0] - 2026-12-01

### Added
- **`EPSG:5186` Subsurface Utility Cross-Section API** (`GET /openapi/v1/subsurface/corridors`, `POST /openapi/v1/subsurface/cross-section`): projects WGS84 cut lines into Korea Central Belt 2010 (`EPSG:5186`) meters, prevents `+26.1%` Web Mercator linear scale distortion, and computes exact chainage, crown/invert burial depth, pipe-to-pipe separation, and excavation strike/clearance risk alerts.
- **RFC 5861 `stale-if-error` WMS Fault Isolation** (`WmsTileCacheService`, `WmsImageController`): preserves expired tiles within a bounded grace window so transient downstream DB failures return the last-known-good PNG with `X-Tile-Cache: STALE_IF_ERROR` and `Warning: 111`.
- **CI Modernization**: upgraded GitHub Actions to Node 24 native actions (`actions/checkout@v6`, `actions/setup-java@v5`) and runner-cached `mvn -B` execution.

## [1.4.0] - 2026-12-01

### Added
- **Revision-Aware `ETag` (`304 Not Modified`) & Bounded LRU WMS Tile Cache** (`WmsTileCacheService`, `WmsImageController`, `/api/v1/wms/cache-stats`): eliminates redundant PNG rendering on repeated map views, supports `EPSG:4326/3857/5179/5186` WMS BBOX, and replaces full-table `GetFeatureInfo` scan with BBox index pre-filtering.
- **Event-Driven Layer Cache Invalidation Webhook** (`POST /api/v1/layers/{layer}/invalidate`): receives after-commit invalidations from `spatial-data-qa`.
- **Bounded-Heap Chunked Streaming Export** (`GET /openapi/v1/features/export`): `StreamingResponseBody` NDJSON/CSV streaming with `CWE-113` CRLF filename sanitization, `CWE-190` `Math.multiplyExact` overflow guard, and formula-injection neutralization.
- **PostgreSQL 16 Service Container CI Verification** alongside H2 + multi-stage `Dockerfile`.

## [1.3.0] - 2026-12-01

### Added
- **Zero-Plaintext `SHA-256` API Key Hashing & Constant-Time Verification**: stores only `keyPrefix` + `SHA-256` digest in `api_keys`, returns plaintext key once on `/apply`, masks identifiers across admin DTOs and `api_usage_rollups`, and verifies digests via `MessageDigest.isEqual` (with dummy digest timing guard).
- **Standard OGC API - Features (Part 1 Core & Part 2 CRS)** (`/openapi/ogc/**`): landing page, conformance, collections, and `/collections/{collectionId}/items` supporting `EPSG:4326`, `EPSG:3857`, `EPSG:5179`, and `EPSG:5186` coordinate output with `Content-Crs` response headers.
- **OpenAPI 3.0.3 Specification & Interactive Swagger UI** (`/v3/api-docs` & `/swagger-ui.html`) compatible with Spring Boot 4.2 / Jackson 3.
- **3D Relative-to-Center (`RTC`) Local-Origin Transform** (`/openapi/v1/transform/local-origin` & `SpatialMapSDK.transformLocalOrigin()`): computes meter offsets (`lx, ly, lz`) and quantifies WebGL `Float32` quantization step reduction.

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
