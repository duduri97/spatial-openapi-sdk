import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Zero-dependency JDK 21 HTTP Load Benchmark Runner (single-file source execution).
 * Usage:
 *   java loadtest/HttpLoadBenchmark.java http://localhost:8080
 */
public class HttpLoadBenchmark {

    record BenchResult(
            String name,
            int vus,
            double durationSec,
            int totalRequests,
            int successCount,
            int failureCount,
            double tps,
            double p50Ms,
            double p95Ms,
            double p99Ms,
            long avgPayloadBytes
    ) {}

    public static void main(String[] args) throws Exception {
        String baseUrl = args.length > 0 ? args[0].replaceAll("/+$", "") : "http://localhost:8080";
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .version(HttpClient.Version.HTTP_1_1)
                .build();

        // Warmup health check
        HttpResponse<String> health = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/actuator/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (health.statusCode() != 200) {
            throw new IllegalStateException("Target server not healthy: HTTP " + health.statusCode());
        }

        List<BenchResult> results = new ArrayList<>();

        // 1. WMS Cold Burst (Singleflight coalescing test: 32 VUs hit identical uncached BBOX simultaneously)
        String coldBbox = "14121111,4506111,14154111,4529111";
        results.add(runOneShotBurst(client, "WMS Cold Burst (Singleflight)", 32, () ->
                HttpRequest.newBuilder(URI.create(baseUrl + "/geoserver/spatial/wms?REQUEST=GetMap&WIDTH=512&HEIGHT=512&CRS=EPSG:3857&BBOX=" + coldBbox))
                        .GET().build()));

        // 2. WMS Hot Cached Tile (50 VUs x 8s)
        results.add(runTimed(client, "WMS Hot Cache (512x512 PNG)", 50, 8, (vu) ->
                HttpRequest.newBuilder(URI.create(baseUrl + "/geoserver/spatial/wms?REQUEST=GetMap&WIDTH=512&HEIGHT=512&CRS=EPSG:3857&BBOX=" + coldBbox))
                        .GET().build()));

        // 3. MVT v2.1 Vector Tile (50 VUs x 8s)
        results.add(runTimed(client, "MVT v2.1 Vector Tile (.pbf)", 50, 8, (vu) ->
                HttpRequest.newBuilder(URI.create(baseUrl + "/tiles/v1/14/13970/6344.mvt"))
                        .GET().build()));

        // 4. Unified Auth ID/PW Login (16 VUs x 8s — CPU-bound PBKDF2 120k iter + AES-256-GCM)
        String loginBody = "{\"loginId\":\"operator01\",\"password\":\"Spatial#2026!\"}";
        results.add(runTimed(client, "Unified Auth ID/PW (PBKDF2 120k)", 16, 8, (vu) ->
                HttpRequest.newBuilder(URI.create(baseUrl + "/api/auth/login"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(loginBody, StandardCharsets.UTF_8))
                        .build()));

        // 5. Telemetry Event Ingest (50 VUs x 8s — text/plain sendBeacon compatible)
        results.add(runTimed(client, "Telemetry Ingest (sendBeacon)", 50, 8, (vu) -> {
            String body = String.format(Locale.ROOT,
                    "{\"sessionId\":\"bench-vu-%d\",\"appId\":\"realtime-3d-twin\",\"eventType\":\"INTERACTION\",\"featureKey\":\"2d_3d_switch\",\"pagePath\":\"/\",\"referrer\":\"https://github.com/duduri97\",\"activeDwellSec\":45}",
                    vu);
            return HttpRequest.newBuilder(URI.create(baseUrl + "/api/telemetry/events"))
                    .header("Content-Type", "text/plain")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
        }));

        System.out.println("\n=== SPATIAL-OPENAPI-SDK REAL HTTP LOAD BENCHMARK ===");
        System.out.println("| Scenario | VUs | Duration | Total Req | Error % | TPS | p50 (ms) | p95 (ms) | p99 (ms) | Avg Payload |");
        System.out.println("| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |");
        for (BenchResult r : results) {
            double errPct = r.totalRequests() == 0 ? 0.0 : (r.failureCount() * 100.0 / r.totalRequests());
            System.out.printf(Locale.ROOT,
                    "| %s | %d | %.2fs | %d | %.2f%% | %.1f | %.2f | %.2f | %.2f | %d B |%n",
                    r.name(), r.vus(), r.durationSec(), r.totalRequests(), errPct,
                    r.tps(), r.p50Ms(), r.p95Ms(), r.p99Ms(), r.avgPayloadBytes());
        }
    }

    @FunctionalInterface
    interface ReqFactory {
        HttpRequest create(int vuId);
    }

    @FunctionalInterface
    interface SimpleReqFactory {
        HttpRequest create();
    }

    private static BenchResult runOneShotBurst(HttpClient client, String name, int vus, SimpleReqFactory factory) throws Exception {
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch doneGate = new CountDownLatch(vus);
        List<Double> latencies = Collections.synchronizedList(new ArrayList<>(vus));
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger fail = new AtomicInteger();
        AtomicLong totalBytes = new AtomicLong();

        long wallStart = System.nanoTime();
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < vus; i++) {
                exec.submit(() -> {
                    try {
                        startGate.await();
                        long t0 = System.nanoTime();
                        HttpResponse<byte[]> resp = client.send(factory.create(), HttpResponse.BodyHandlers.ofByteArray());
                        double ms = (System.nanoTime() - t0) / 1_000_000.0;
                        latencies.add(ms);
                        if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                            ok.incrementAndGet();
                            totalBytes.addAndGet(resp.body().length);
                        } else {
                            fail.incrementAndGet();
                        }
                    } catch (Exception e) {
                        fail.incrementAndGet();
                    } finally {
                        doneGate.countDown();
                    }
                });
            }
            startGate.countDown();
            doneGate.await();
        }
        double elapsedSec = Math.max(0.001, (System.nanoTime() - wallStart) / 1_000_000_000.0);
        return summarize(name, vus, elapsedSec, ok.get(), fail.get(), totalBytes.get(), latencies);
    }

    private static BenchResult runTimed(HttpClient client, String name, int vus, int seconds, ReqFactory factory) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
        List<Double> latencies = Collections.synchronizedList(new ArrayList<>(4096));
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger fail = new AtomicInteger();
        AtomicLong totalBytes = new AtomicLong();
        CountDownLatch done = new CountDownLatch(vus);

        long wallStart = System.nanoTime();
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < vus; i++) {
                final int vuId = i + 1;
                exec.submit(() -> {
                    try {
                        while (System.nanoTime() < deadline) {
                            long t0 = System.nanoTime();
                            HttpResponse<byte[]> resp = client.send(factory.create(vuId), HttpResponse.BodyHandlers.ofByteArray());
                            double ms = (System.nanoTime() - t0) / 1_000_000.0;
                            latencies.add(ms);
                            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                                ok.incrementAndGet();
                                totalBytes.addAndGet(resp.body().length);
                            } else {
                                fail.incrementAndGet();
                            }
                        }
                    } catch (Exception e) {
                        fail.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                });
            }
            done.await();
        }
        double elapsedSec = Math.max(0.001, (System.nanoTime() - wallStart) / 1_000_000_000.0);
        return summarize(name, vus, elapsedSec, ok.get(), fail.get(), totalBytes.get(), latencies);
    }

    private static BenchResult summarize(
            String name, int vus, double elapsedSec, int ok, int fail, long totalBytes, List<Double> latencies) {
        int total = ok + fail;
        Collections.sort(latencies);
        double p50 = percentile(latencies, 0.50);
        double p95 = percentile(latencies, 0.95);
        double p99 = percentile(latencies, 0.99);
        long avgBytes = ok == 0 ? 0 : totalBytes / ok;
        return new BenchResult(name, vus, elapsedSec, total, ok, fail, total / elapsedSec, p50, p95, p99, avgBytes);
    }

    private static double percentile(List<Double> sorted, double p) {
        if (sorted.isEmpty()) return 0.0;
        int idx = (int) Math.min(sorted.size() - 1, Math.floor(sorted.size() * p));
        return sorted.get(idx);
    }
}
