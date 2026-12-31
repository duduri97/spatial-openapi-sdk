# ⚡ 공간 OpenAPI

[![CI](https://github.com/duduri97/spatial-openapi-sdk/actions/workflows/ci.yml/badge.svg)](https://github.com/duduri97/spatial-openapi-sdk/actions/workflows/ci.yml)

지도 타일과 공간분석을 API로 내주는 게이트웨이입니다. API 키 발급과 호출량 제한, 사용 기록까지 다뤘어요.

**[▶ Codespaces로 바로 실행](https://codespaces.new/duduri97/spatial-openapi-sdk)** · [PostGIS 측정 결과](docs/POSTGIS_TILE_BENCHMARK.md) · [목록·검색·내보내기 측정 결과](docs/FEATURE_QUERY_BENCHMARK.md) · [연결 풀 측정 결과](docs/CONNECTION_POOL_BENCHMARK.md) · [메모리 DB 부하 시험](docs/LOAD_TEST_REPORT.md)

## 구조

```mermaid
flowchart LR
    A[API 요청] --> K[키 확인] --> L[호출량 제한] --> S[주변 검색 · 좌표 변환]
    T[지도 타일 요청] --> Z{축척}
    Z -->|넓은 화면| O[(요약 표)]
    Z -->|좁은 화면| P[(점 데이터 + 공간 인덱스)]
    O --> M[PostGIS가 타일 만들기]
    P --> M
    M ~~~ pad["&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;&nbsp;"]
    style pad fill:none,stroke:none
```

## 숫자로 보면

가상 점 100만 건을 PostGIS에 넣고, 같은 데이터를 두 방법으로 타일로 만들어 비교했습니다. ([조건과 전체 결과](docs/POSTGIS_TILE_BENCHMARK.md))

| 화면 | B-Tree + 자바 (`/tiles/v1`, 점을 모두 담던 때) | PostGIS (`/tiles/v2`) | 타일 크기 |
| --- | ---: | ---: | --- |
| 여러 시·도 (축척 8) | 515ms | **2.7ms** | 5.4MB → 18KB |
| 시·군 (축척 11) | 9~10ms | 3.2~3.5ms | 약 350KB → 15KB |
| 동네 (축척 14) | 0.8~1.0ms | 0.5~0.6ms | 같음 |

- 넓은 화면은 데이터의 11%를 읽어야 해서 공간 인덱스만으로는 빨라지지 않았습니다. 그래서 칸별 개수를 미리 묶어 둔 요약 표를 씁니다.
- 느린 넓은 화면 요청이 DB 연결 10개를 붙잡으면, 동네 타일의 p95가 약 5ms에서 0.3~1.1초로 늘었습니다. 연결을 30개로 늘려도 0.17~0.19초였고, 조회를 고치니 **연결 10개 그대로 약 5ms**였습니다. ([조건과 전체 결과](docs/CONNECTION_POOL_BENCHMARK.md))
- 서버 두 대에 하루 200건짜리 키로 600건을 보내면, 서버마다 따로 셀 때는 400건이 통과했고 PostgreSQL에서 함께 세니 **정확히 200건**이었습니다. ([조건과 전체 결과](docs/TWO_SERVER_LIMITS.md))
- 메모리 512MB 서버에서 100만 건 내보내기는 메모리 부족으로 실패했는데, 2,000건씩 나눠 읽으니 **1.6~2.8초에 끝났습니다**. 90만 건 뒤의 목록 한 쪽은 3~4초에서 1~2ms로 줄었습니다. ([조건과 전체 결과](docs/FEATURE_QUERY_BENCHMARK.md))
- 점 100만 건에서 다각형 안의 점을 셀 때, 길쭉한 대각선 구역은 통째로 찾으면 166~201ms, 잘게 나눠 찾으면 **28~39ms**였습니다. 작은 구역은 나누지 않는 편이 나아서 크기에 따라 고릅니다. ([조건과 전체 결과](docs/ANALYSIS_BENCHMARK.md))
- 넓은 지도 이미지는 점을 모두 그리느라 전국 화면 한 장에 22~32초가 걸렸습니다. 칸별로 묶어 그리니 **15~23ms**이고, 메모리 512MB 서버에 24장을 동시에 불러도 모두 나옵니다. ([조건과 전체 결과](docs/MAP_PICTURE_BENCHMARK.md))
- 같은 이미지 타일을 24번 동시에 불러도 렌더는 **1회**입니다. (테스트로 횟수 확인)

## 할 수 있는 것

- 🗺️ 벡터 타일(MVT)·이미지 타일(WMS) 제공
- 🔑 API 키는 원문 대신 SHA-256 해시만 저장, 이메일은 AES-256-GCM으로 암호화
- 🚦 키마다 초당·하루 호출량 제한 (PostgreSQL을 쓰면 서버가 여러 대여도 함께 셈)
- 📥 가까운 순서로 주변 검색, 100만 건도 나눠 읽어 내보내기
- 📐 GeoJSON 도형의 넓이·버퍼·겹침 계산, 구역 안에 있는 점 세기

## 이렇게 만든 이유

- **키는 해시만 저장:** 발급할 때 한 번만 보여 주면 되니 원문을 둘 이유가 없습니다. DB가 새어 나가도 키는 알 수 없습니다.
- **넓은 화면은 요약 표:** 실행계획을 보니 읽을 점이 너무 많은 것이 문제였습니다. 인덱스를 더하는 대신 읽을 양을 줄였습니다.
- **같은 타일 요청은 합치기:** 캐시가 비었을 때 같은 그림을 여러 번 그리지 않게 합니다.

## 한계

- 요약 표는 서버를 처음 켤 때만 만듭니다. 데이터가 바뀌면 다시 만들어야 합니다.
- 요청 합치기는 서버마다 따로 합니다. 서버가 두 대면 같은 타일을 두 번 그릴 수 있습니다.
- 호출량은 PostgreSQL 프로필에서만 함께 셉니다. 기본값인 메모리 DB는 서버 한 대용입니다.
- 점이 2,000개를 넘는 지도 이미지는 점 하나하나가 아니라 칸별로 묶은 모습입니다. PostGIS가 없으면 넓은 범위에서 느립니다.
- 내보내는 동안 데이터가 바뀌면 한 시점의 모습이 아닐 수 있습니다.
- 저장하고 찾는 데이터는 점뿐입니다. 구역은 다각형으로 보낼 수 있지만, 건물 같은 다각형 데이터는 재지 않았습니다.

## 실행

```bash
./mvnw test
./mvnw spring-boot:run   # http://localhost:8080 (설치할 것 없이 메모리 DB로)

# PostGIS 타일까지
docker compose up -d postgis
./mvnw spring-boot:run -Dspring-boot.run.profiles=postgis
```

설계와 API 상세는 [docs/DETAILS.md](docs/DETAILS.md)에 있습니다.

`Java 21` · `Spring Boot` · `PostGIS` · MIT License
