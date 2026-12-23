# ⚡ 공간 OpenAPI

[![CI](https://github.com/duduri97/spatial-openapi-sdk/actions/workflows/ci.yml/badge.svg)](https://github.com/duduri97/spatial-openapi-sdk/actions/workflows/ci.yml)

지도 타일과 공간분석을 API로 내주는 게이트웨이입니다. API 키 발급·암호화·호출량 제한·권한까지 다뤘어요.

**[▶ Codespaces로 바로 실행](https://codespaces.new/duduri97/spatial-openapi-sdk)** · [부하 시험 보고서](docs/LOAD_TEST_REPORT.md)

## 숫자로 보면

| 항목 | 결과 |
| --- | --- |
| 같은 이미지 타일 동시 요청 24건 | 렌더 **1회**로 합침 (테스트로 횟수 확인) |
| 벡터 타일(MVT) 처리량 | 11,182 TPS (p95 11.55ms) ※ |
| 이미지 타일 대비 전송량 | -96.5% ※ |
| 테스트 커버리지 | JaCoCo **87.9%** (JUnit 39개) |

※ 같은 PC에서 메모리 DB(H2)로, 도형 8개가 든 타일 하나를 50명이 동시에 부른 값입니다. PostGIS로 잰 값이 아닙니다.

## 할 수 있는 것

- 🗺️ 벡터 타일(MVT)·이미지 타일(WMS) 제공
- 🔑 API 키를 AES-256-GCM으로 암호화해 저장
- 🚦 키별 호출량 제한과 IP 허용 목록
- 📐 버퍼·교차 같은 공간분석 6종

## 실행

```bash
./mvnw test
./mvnw spring-boot:run   # http://localhost:8080
```

설계와 API 상세는 [docs/DETAILS.md](docs/DETAILS.md)에 있습니다.

`Java 21` · `Spring Boot` · `PostgreSQL` · `GeoServer` · MIT License
