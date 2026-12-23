# ⚡ 공간 OpenAPI

[![CI](https://github.com/duduri97/spatial-openapi-sdk/actions/workflows/ci.yml/badge.svg)](https://github.com/duduri97/spatial-openapi-sdk/actions/workflows/ci.yml)

지도 타일과 공간분석을 API로 내주는 게이트웨이입니다. API 키 발급·암호화·호출량 제한·권한까지 다뤘어요.

**[▶ Codespaces로 바로 실행](https://codespaces.new/duduri97/spatial-openapi-sdk)** · [PostGIS 측정 결과](docs/POSTGIS_TILE_BENCHMARK.md) · [메모리 DB 부하 시험](docs/LOAD_TEST_REPORT.md)

## 숫자로 보면

가상 점 100만 건을 PostGIS에 넣고, 같은 데이터를 두 방법으로 타일로 만들어 비교했습니다. ([조건과 전체 결과](docs/POSTGIS_TILE_BENCHMARK.md))

| 화면 | B-Tree + 자바 (`/tiles/v1`) | PostGIS (`/tiles/v2`) | 타일 크기 |
| --- | ---: | ---: | --- |
| 여러 시·도 (축척 8) | 515ms | **2.7ms** | 5.4MB → 18KB |
| 시·군 (축척 11) | 9~10ms | 3.2~3.5ms | 약 350KB → 15KB |
| 동네 (축척 14) | 0.8~1.0ms | 0.5~0.6ms | 같음 |

- 넓은 화면은 데이터의 11%를 읽어야 해서 공간 인덱스만으로는 빨라지지 않았습니다. 그래서 칸별 개수를 미리 묶어 둔 요약 표를 씁니다.
- 같은 이미지 타일을 24번 동시에 불러도 렌더는 **1회**입니다. (테스트로 횟수 확인)

## 할 수 있는 것

- 🗺️ 벡터 타일(MVT)·이미지 타일(WMS) 제공
- 🔑 API 키는 원문 대신 SHA-256 해시만 저장, 이메일은 AES-256-GCM으로 암호화
- 🚦 키별 호출량 제한과 IP 허용 목록
- 📐 버퍼·교차 같은 공간분석 6종

## 실행

```bash
./mvnw test
./mvnw spring-boot:run   # http://localhost:8080 (설치할 것 없이 메모리 DB로)

# PostGIS 타일까지
docker compose up -d postgis
./mvnw spring-boot:run -Dspring-boot.run.profiles=postgis
```

설계와 API 상세는 [docs/DETAILS.md](docs/DETAILS.md)에 있습니다.

`Java 21` · `Spring Boot` · `PostGIS` · `GeoServer` · MIT License
