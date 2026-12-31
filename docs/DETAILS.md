> 짧은 소개는 [README](../README.md)에 있습니다. 이 문서는 설계와 검증 상세입니다.

# spatial-openapi-sdk (`v2.6.0`)

[![CI](https://github.com/duduri97/spatial-openapi-sdk/actions/workflows/ci.yml/badge.svg)](https://github.com/duduri97/spatial-openapi-sdk/actions/workflows/ci.yml)
[![JaCoCo 87.1%](https://img.shields.io/badge/Coverage-JaCoCo_87.1%25-10b981)](https://github.com/duduri97/spatial-openapi-sdk/actions)
[![Open in GitHub Codespaces](https://img.shields.io/badge/Codespaces-1--Click_Run-0ea5e9?logo=github)](https://codespaces.new/duduri97/spatial-openapi-sdk)

**공공 공간정보 OpenAPI 게이트웨이를 Java 21 · Spring Boot 4로 다시 설계한 저장소입니다.** API 키 인증·호출량 제한·벡터 타일·WMS 캐시·통합 인증을 회사 코드 없이 합성 데이터로 구현했습니다.

- **결과:** PostGIS 점 100만 건에서 넓은 화면 벡터 타일 `515ms → 2.7ms` ([조건과 전체 결과](POSTGIS_TILE_BENCHMARK.md)) · 느린 요청이 연결 풀을 붙잡을 때의 대기 시간 측정 ([결과](CONNECTION_POOL_BENCHMARK.md)) · 서버 두 대의 호출량 제한 `400건 → 200건`(하루 한도 200건, [결과](TWO_SERVER_LIMITS.md)) · 메모리 DB 부하 시험 `11,182 TPS` (도형 8개 타일 기준) · 동시 캐시 미스 24건을 렌더 1회로 병합(테스트로 횟수 확인) · JaCoCo `87.1%` (JUnit `44` + PostgreSQL·PostGIS `12`)
- **바로 보기:** [부하 테스트 리포트](LOAD_TEST_REPORT.md) · [Codespaces로 바로 실행](https://codespaces.new/duduri97/spatial-openapi-sdk) · [암호화·Blind Index 시뮬레이터](https://duduri97.github.io/tools/crypto-blind-index/?from=github)

> **English TL;DR**: Java 21 / Spring Boot 4 spatial OpenAPI & OGC gateway featuring **PostGIS vector tiles (1M points, zoom-8 tile `515 ms -> 2.7 ms` with a pre-aggregated overview)** and a pure-Java MVT v2.1 encoder, WMS `Singleflight` stampede coalescing (`24 concurrent cold misses -> 1 render`, asserted in tests), unified `ID/PW · SSO · Email OTP` auth (`AES-256-GCM` + `HMAC-SHA256 Blind Index` + `PBKDF2`), temporary **Role Proxy delegation** (anti-chaining + 14d TTL) & **IPv4 CIDR access-policy evaluator** (not wired into the API key filter yet), dynamic `CSP frame-ancestors` embed gateway, and **JaCoCo `87.9%` line coverage** (`>= 80%` CI gate).

![관제 및 API 모니터링 콘솔 프리뷰](preview-v140-gateway.png)

## 만든 배경

- **실무 경험:** 공공 공간정보 플랫폼에서 OpenAPI 이용 신청·승인, 키 발급·회수, 호출량 확인 기능과 JavaScript 지도 SDK를 개발하고, 개발보안 점검 지적 사항을 조치했습니다.
- **이 저장소에서 한 것:** 회사 코드 없이 Spring Boot로 API 키 인증·호출량 제한·좌표 변환·OGC 표준 조회·WMS 캐시를 갖춘 게이트웨이를 공개·합성 데이터로 다시 설계했습니다.
- **실무와의 연결:** 키를 평문으로 저장하지 않는 방식, 요청 로그가 쌓이는 문제 같은 운영 고민을 코드와 테스트로 정리했습니다.

## 4-Repo 생태계 내 역할

본 레포지토리는 단독으로도 완전하게 실행되며, 로컬에서 [realtime-3d-twin](https://github.com/duduri97/realtime-3d-twin) · [sql-tuning-lab](https://github.com/duduri97/sql-tuning-lab) · [spatial-data-qa](https://github.com/duduri97/spatial-data-qa)와 함께 실행할 경우 **검증 통과 안전구역 발행 조회, 3D 설비 좌표의 `EPSG:5179/5186` · `RTC(lx, ly, lz)` 실시간 변환, OGC WMS 타일 및 보안·활동 롤업 메트릭을 제공**합니다.

```mermaid
flowchart LR
    QA["spatial-data-qa (:8082)"] -->|"검증 통과 안전구역"| GIS
    Twin["realtime-3d-twin (:5173)\nor OpenLayers / QGIS"] -->|"X-API-Key"| Filter["ApiKeyAuthFilter\n(SHA-256 상수시간 · Token Bucket · Quota)"]
    Filter --> GIS["SpatialOpenApi & OgcFeaturesController\n(OGC Features · CRS · RTC · WMS)"]
    Filter --> Rollup["ApiUsageMetricsService\n(무잠금 배치 롤업)"]
    GIS --> DB[("PostgreSQL/PostGIS\nor H2")]
    Rollup --> DB
```

## 핵심 설계 포인트

1. **평문 없는 `SHA-256` 상수시간 API 키 보안**: DB에는 `keyPrefix`와 `SHA-256` 해시(`keyHash`)만 저장하고 원문 키는 발급 시 단 1회만 반환합니다. 인증 시 `MessageDigest.isEqual` 상수시간 비교(빈 접두어 더미 비교 포함)로 타이밍 부채널을 완화하며, 롤업 테이블에도 마스킹 식별자만 저장합니다.
2. **OGC API - Features (Part 1 Core & Part 2 CRS) & OpenAPI 3.0**: `/openapi/ogc/collections/{id}/items`에서 `crs=EPSG:5179|5186|3857|4326` 동적 좌표 변환 및 `Content-Crs` 표준 헤더를 지원하며, `/v3/api-docs`와 `/swagger-ui.html`을 내장 제공합니다.
3. **3D 로컬 원점 (`RTC lx, ly, lz`) 변환**: 대규모 투영좌표를 WebGL `Float32` 버퍼에 직접 업로드할 때 발생하는 정점 떨림(Jitter)을 막기 위해 기준점 상대 오프셋(`lx, ly, lz`)과 `Float32` 양자화 스텝(mm)을 계산합니다.
4. **2단계 유량 제어 & 무잠금 배치 롤업**: 초당 **Token Bucket(`Retry-After`)** + 일일 Quota 제어와 `ConcurrentHashMap.merge` 기반 롤백 안전(`O(1)`) 배치 플러시로 동기 DB 병목과 로그 행 폭증을 동시에 제거했습니다.
5. **좌표 변환과 주변 검색**: 외부 네이티브 의존성 없이 `EPSG:4326/3857/5179/5186` 정·역변환을 하고 PostGIS 결과와 비교해 시험합니다. 주변 검색은 PostGIS에서 `geography` 인덱스를 가까운 순서로 따라가며, 메모리 DB에서는 사각형으로 먼저 거른 뒤 거리를 계산합니다.
6. **단일 원장 통합 인증 (`AES-256-GCM` + `HMAC Blind Index`) & 한시 권한 위임(`RoleProxy` / `CIDR`)**: 이메일 등 PII는 매번 다른 96-bit 랜덤 IV로 암호화(`v1:k1:...`)하면서 `HMAC-SHA256` Blind Index로 `O(1) UNIQUE` 조회를 유지하고, 권한 위임 시 자기위임 및 프록시 보유자의 연쇄 재위임(proxy-to-proxy)을 원천 차단합니다.

## 🔬 엔지니어링 Deep-Dive (Singleflight & Anti-Chained RoleProxy)

```mermaid
sequenceDiagram
    participant C as "24 Concurrent Clients"
    participant SF as "WmsTileCacheService (Singleflight)"
    participant R as "WMS Renderer / Upstream"
    C->>SF: "GET /geoserver/spatial/wms (Cold Tile Key K)"
    Note over SF: "1st thread creates CompletableFuture in inFlight map;\n23 threads await the exact same future"
    SF->>R: "1 Upstream Render Call (instead of 24)"
    R-->>SF: "PNG Bytes + ETag (Epoch)"
    SF-->>C: "All 24 clients receive the identical tile"
```

## 빠른 실행

```bash
# 테스트 + JaCoCo 커버리지 리포트
./mvnw test jacoco:report

# 로컬 실행 (:8080, OpenLayers 데모 · Swagger UI · 3D 트윈 연동 대기)
./mvnw spring-boot:run
```

## 주요 API

| Method | Path | 설명 |
|---|---|---|
| `GET` | `/swagger-ui.html` · `/v3/api-docs` | **OpenAPI 3.0.3 명세 및 인터랙티브 Swagger UI** |
| `GET` | `/openapi/ogc/collections/{id}/items` | **OGC API - Features Part 1·2** 피처 조회 (`crs`, `bbox`, `Content-Crs` 헤더). 다음 쪽은 응답의 `next` 주소(`after`)로 이어 읽음 |
| `GET` | `/openapi/v1/transform/local-origin` | **3D 로컬 원점(`RTC lx, ly, lz`) 변환 및 `Float32` 양자화 오차(mm) 분석** |
| `GET` | `/openapi/v1/transform` | 좌표계 변환 (`EPSG:4326` / `3857` / `5179` / `5186`) |
| `GET` | `/openapi/v1/features/geojson` | 레이어/BBox 기준 RFC 7946 GeoJSON 조회. 기본 1,000건·최대 5,000건, 잘리면 `truncated: true` |
| `GET` | `/openapi/v1/features/nearby` | 중심 좌표에서 가까운 순서대로 검색. 기본 100건·최대 1,000건, 잘리면 `truncated: true` |
| `GET` | `/openapi/v1/published-layers/{layer}/geojson` | `spatial-data-qa` 검수 통과 안전구역 배포본 조회 |
| `GET` · `POST` | `/openapi/v1/subsurface/corridors` · `/cross-section` | **`EPSG:5186` 지하 매설관로 종단면(`Chainage`·심도) 및 평행 굴착 복도 버퍼(`denom=0` 사각지대 제거) 이격 경보** |
| `GET` | `/openapi/v1/features/export` | **2,000건씩 읽는 스트리밍 내보내기(`NDJSON`/`CSV`, `CWE-113` 방어)**. 최대 200만 행, 동시에 8개까지(넘으면 `503`) |
| `GET` | `/geoserver/spatial/wms` | **`Singleflight` 스탬피드 병합(`COALESCED_HIT`) · 레이어별 Epoch · `ETag`(`304`) · `stale-if-error` OGC WMS**. 점이 2,000개를 넘으면 칸별로 묶어 그림. 동시에 4장까지 그리고 10초 넘게 기다리면 `503` ([측정과 한계](MAP_PICTURE_BENCHMARK.md)) |
| `POST` | `/api/v1/layers/{layer}/invalidate` | `spatial-data-qa` 배포·롤백 시 WMS 타일 캐시 즉시 무효화 웹훅 |
| `GET` | `/api/v1/wms/cache-stats` | WMS 타일 캐시 히트율·304 응답 수·리비전 에포크 조회 |
| `POST` | `/api/v1/keys/apply` | `SHA-256` 해시 기반 API 키 발급 신청 (원문 1회 반환, `PENDING`) |
| `POST` | `/api/v1/keys/{id}/approve` · `/revoke` | API 키 승인(`APPROVED`) · 회수(`REVOKED`) — 마스킹 요약 DTO 반환 |
| `GET` | `/api/v1/metrics/summary` | 무잠금 배치 롤업 통계 및 로그 행 절감률 조회 |
| `POST` | `/api/v1/monitor/beacon` | 사용자 화면 활동(`PAGE_VIEW·CLICK·DWELL·EXPORT`) 비콘 멱등 수집 |
| `GET` | `/api/v1/monitor/dashboard` | 실시간 활동·보안차단(`401/403/429`) 카탈로그 해석 및 PII 마스킹 에러 클러스터 조회 |
| `POST` | `/api/auth/login` · `/sso/exchange` · `/otp/verify` | 단일 통합 원장(`auth_accounts`) 기반 `ID/PW · SSO · Email OTP` 인증 및 `AES-256-GCM`/`HMAC Blind Index` 암복호화 |
| `POST` · `GET` | `/api/telemetry/events` · `/summary` · `/report.md` | 쿠키리스 방문·활성 체류시간(`sendBeacon`) 수집 및 주간/월간 Markdown 리포트 생성 |
| `GET` · `PUT` | `/embed/map` · `/api/v1/layers/{layer}/security-grade` | API 키별 동적 `CSP frame-ancestors` 임베드 게이트웨이(`apiKey` URL 제거) · Fail-Fast 보안등급(`403`, 30초 TTL) |
| `GET` | `/api/v1/sdk/download.zip` | 오리진·CRS가 주입된 폐쇄망 호환 맞춤형 JS 지도 SDK `.zip` 동적 패키징 |
| `POST` | `/openapi/v1/analysis/measure` · `/buffer` · `/overlay` | GeoJSON 도형의 넓이·길이·중심, 버퍼(0.1m~50km), 두 도형의 겹침과 거리 ([한도와 계산 방법](ANALYSIS_BENCHMARK.md#보내는-도형의-한도)) |
| `POST` | `/openapi/v1/analysis/features-within` | 구역(Polygon·MultiPolygon) 안의 점을 레이어별로 세고 번호 순으로 일부를 돌려줌. 경계 위의 점도 셈 ([측정](ANALYSIS_BENCHMARK.md)) |
| `POST` · `GET` | `/api/v1/analysis/execute` · `/catalog` · `/history` | 좌표 한두 개로 하는 간단한 계산 6종(`BUFFER/DISTANCE/AREA_LENGTH/INTERSECT_CHECK/BBOX_CLIP/CENTROID`). 도형은 받지 않음. 기록은 사람마다 최근 20건이며, 사람을 구분하는 `X-Actor-Id`는 **시연용**이라 확인하지 않고 믿음 |
| `POST` · `GET` | `/api/v1/files/stage` · `/{groupId}/commit` · `/exports/jobs` | 2단계 커밋 파일 원장(IDOR 방어) · 비동기 Export(`202`, 타인 `404` 격리) · 타임아웃 `confirmApplied` · 5-엔드포인트 화이트리스트 Playground |
| `GET` · `PUT` · `POST` | `/api/v1/ops/policies` · `/errors/fingerprint` | 런타임 정책 핫스왑(30초 TTL + 범위 폴백) · PII/시크릿 자동 마스킹 오류 핑거프린터 |
| `GET` | `/api/v1/portal/suggest` · `/categories` · `/featured-layers` | 실시간 레이어 자동완성 · Fail-Closed 분류별 집계 · 추천 레이어 미리보기 메타데이터 |
| `POST` · `GET` | `/api/v1/governance/proxies` · `/access-policy/evaluate` | **한시 권한 위임(`RoleProxy`: 자기위임·재위임 차단, 최대 14일 자동만료·감사 회수)** · **IPv4 CIDR(차단 우선) + 업무시간 접근 정책 계산** (시험용 API, 키 인증 필터에는 아직 연결하지 않음) |
| `Filter` | `GatewayTrustHeaderFilter` · `SecurityGuardrails` | 외부 `/internal/**` `403` 차단 · 단일 `X-Caller-Service` 검증 · SSRF/XXE/IDOR/`CWE-190`/`CWE-113`/CSV Formula/매직바이트 방어 (**JaCoCo Line `87.9%`**, `44/44` JUnit) |

## HTTP 부하 테스트 실측 요약 ([상세 리포트](LOAD_TEST_REPORT.md))

`loadtest/HttpLoadBenchmark.java`(JDK 21 가상 스레드) 및 `loadtest/k6-spatial-benchmark.js`로 로컬 서버에 실제 동시 부하를 측정한 결과입니다.

| 시나리오 | VUs | TPS | p50 (ms) | p95 (ms) | p99 (ms) | 평균 응답 크기 | 에러율 |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **WMS Cold Burst (`Singleflight`)** | 32 | 91.5 | 335.58 | 338.16 | 338.78 | 26,776 B | `0.00%` |
| **WMS Hot Cache (512×512 PNG)** | 50 | 7,474.8 | 3.69 | 22.09 | 50.88 | 26,776 B | `0.00%` |
| **MVT v2.1 Vector Tile (`.pbf`)** | 50 | **11,182.5** | 3.23 | **11.55** | 20.97 | **935 B (`-96.5%`)** | `0.00%` |
| **Unified Auth (`PBKDF2` 120k)** | 16 | 228.1 | 64.46 | 109.24 | 191.12 | 557 B | `0.00%` |
| **Telemetry Ingest (`sendBeacon`)** | 50 | **9,618.2** | 3.44 | 15.34 | 28.91 | 73 B | `0.00%` |

## 공간데이터 QA 배포본 조회

`spatial-data-qa` 로컬 서비스를 8082 포트에서 실행한 뒤 SDK를 아래와 같이 시작합니다.

```powershell
$env:SPATIAL_QA_BASE_URL = 'http://127.0.0.1:8082'
.\mvnw.cmd spring-boot:run
```

## GeoServer(Docker) 레이어 발행

```powershell
docker compose up -d
.\scripts\publish-geoserver.ps1
```

## 관련 저장소·도구

> **Ecosystem Navigation**: [🌐 Tool Hub (`duduri97.github.io`)](https://duduri97.github.io/?from=github) · [🧊 `realtime-3d-twin`](https://github.com/duduri97/realtime-3d-twin) · [**🛡️ `spatial-openapi-sdk`**](https://github.com/duduri97/spatial-openapi-sdk) · [⚡ `sql-tuning-lab`](https://github.com/duduri97/sql-tuning-lab) · [🗺️ `spatial-data-qa`](https://github.com/duduri97/spatial-data-qa) · [👤 Profile](https://github.com/duduri97)
>
> **Try Companion Zero-Upload Browser Tools**: [🔐 AES-256-GCM + Blind Index Simulator](https://duduri97.github.io/tools/crypto-blind-index/?from=github) · [🧭 Korean CRS Converter (`ko`/`en`)](https://duduri97.github.io/tools/crs-converter/?from=github) · [📐 WKT ↔ GeoJSON Map Editor (`ko`/`en`)](https://duduri97.github.io/tools/wkt-geojson/?from=github)
