# HTTP Load Benchmark & Bottleneck Analysis

Reproducible HTTP concurrency benchmark against `spatial-openapi-sdk` (`Spring Boot 4.2`, `Java 21`, embedded Tomcat + H2 in-memory profile on local loopback).

> The vector tile in this report holds 8 features and comes from an in-memory database. For PostGIS with 1,000,000 points see [POSTGIS_TILE_BENCHMARK.md](POSTGIS_TILE_BENCHMARK.md).

## How to Reproduce

1. Start the server:
   ```bash
   ./mvnw -B -DskipTests package
   java -jar target/spatial-openapi-sdk-2.0.0.jar --server.port=8080
   ```
2. Run either the zero-dependency JDK 21 virtual-thread load runner or the standard `k6` script:
   ```bash
   # Option A: Zero-dependency JDK 21 runner
   java loadtest/HttpLoadBenchmark.java http://localhost:8080

   # Option B: Grafana k6
   k6 run -e BASE_URL=http://localhost:8080 loadtest/k6-spatial-benchmark.js
   ```

## Measured Results (`2026-12-10`)

| Scenario | VUs | Duration | Total Req | Error % | TPS | p50 (ms) | p95 (ms) | p99 (ms) | Avg Payload |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **WMS Cold Burst (Singleflight)** | 32 | 0.35s | 32 | 0.00% | 91.5 | 335.58 | 338.16 | 338.78 | 26,776 B |
| **WMS Hot Cache (512x512 PNG)** | 50 | 8.01s | 59,837 | 0.00% | 7,474.8 | 3.69 | 22.09 | 50.88 | 26,776 B |
| **MVT v2.1 Vector Tile (`.pbf`)** | 50 | 8.00s | 89,484 | 0.00% | **11,182.5** | 3.23 | **11.55** | 20.97 | **935 B** |
| **Unified Auth ID/PW (PBKDF2 120k)** | 16 | 8.05s | 1,837 | 0.00% | 228.1 | 64.46 | 109.24 | 191.12 | 557 B |
| **Telemetry Ingest (`sendBeacon`)** | 50 | 8.00s | 76,962 | 0.00% | **9,618.2** | 3.44 | 15.34 | 28.91 | 73 B |

## Engineering Takeaways

1. **MVT v2.1 vs Cached WMS PNG (`-96.5%` payload, `+49.6%` TPS)**
   - Switching from 512x512 raster PNG (`26,776 B`) to binary Protobuf MVT (`935 B`) reduced network transfer by **96.5%**, raised 50-VU throughput from **7,474.8 TPS to 11,182.5 TPS**, and cut `p95` latency nearly in half (`22.09 ms -> 11.55 ms`).
2. **Singleflight Coalescing Under Cold Cache Stampede**
   - When 32 concurrent virtual users requested the exact same uncached BBOX simultaneously, all 32 responses completed within a tight **3.2 ms spread** (`p50 335.58 ms` vs `p99 338.78 ms`, `0.00%` error), confirming that in-flight requests coalesced onto a single render instead of stampeding upstream/renderer threads.
3. **CPU-Bound Auth Bulkhead Necessity**
   - `PBKDF2WithHmacSHA256` (120,000 iterations) + `AES-256-GCM` PII decryption intentionally consumes CPU (`~64.5 ms` median, `228.1 TPS` at 16 VUs) to resist brute-force attacks. In production, `/api/auth/login` should remain isolated behind dedicated rate limiting and thread-pool bulkheads so login spikes cannot starve `11k+ TPS` map tile serving.
4. **Low-Overhead Cookieless Telemetry**
   - `POST /api/telemetry/events` (`text/plain` `navigator.sendBeacon` compatible) sustained **9,618.2 TPS** (`p95 15.34 ms`, `0.00%` error) across 76,962 events.
