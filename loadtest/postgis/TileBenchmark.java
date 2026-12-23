import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * /tiles/v1 (B-tree + Java encoder) against /tiles/v2 (GiST + ST_AsMVT) on the same tiles, taking turns.
 *   java loadtest/postgis/TileBenchmark.java http://localhost:8080 tiles.csv      (csv lines: z,x,y)
 */
public class TileBenchmark {

    record Tile(int z, int x, int y) {}

    static final class Result {
        final List<Double> ms = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger failed = new AtomicInteger();
        double seconds;
        long bytes, features;

        synchronized void add(double t, long b, long f) {
            ms.add(t);
            bytes += b;
            features += f;
        }
    }

    static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
    static final int ROUNDS = 3;
    static String base;

    public static void main(String[] args) throws Exception {
        base = args[0].replaceAll("/+$", "");
        Map<Integer, List<Tile>> byZoom = new TreeMap<>();
        for (String line : Files.readAllLines(Path.of(args[1]))) {
            String[] p = line.trim().split(",");
            Tile t = new Tile(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]));
            byZoom.computeIfAbsent(t.z(), k -> new ArrayList<>()).add(t);
        }

        int different = 0, compared = 0;
        long points = 0, gap = 0;
        for (int z : new int[]{14, 16}) {
            for (Tile t : byZoom.get(z)) {
                compared++;
                long v1 = features(get("v1", t)), v2 = features(get("v2", t));
                points += v1;
                gap += Math.abs(v1 - v2);
                different += v1 == v2 ? 0 : 1;
            }
        }
        System.out.println("### tiles where v1 and v2 returned different point counts at z14, z16: " + different + " of " + compared
                + " (" + gap + " of " + points + " points)");

        header("### API, one user");
        for (int z : byZoom.keySet()) {
            compare(byZoom.get(z), z, 1, z <= 11 ? 4 : 3);
        }
        header("### API, 16 users at once");
        for (int z : new int[]{14, 16}) {
            compare(byZoom.get(z), z, 16, 5);
        }
        List<Tile> mixed = byZoom.values().stream().flatMap(List::stream).toList();
        run("v2", mixed, 16, 2, new Result());
        Result all = new Result();
        run("v2", mixed, 16, 10, all);
        print("mixed", "v2", all);
    }

    static void compare(List<Tile> tiles, int z, int users, int seconds) throws Exception {
        Result v1 = new Result(), v2 = new Result();
        run("v1", tiles, users, 2, new Result());
        run("v2", tiles, users, 2, new Result());
        for (int r = 0; r < ROUNDS; r++) {
            boolean oldFirst = r % 2 == 0;
            run(oldFirst ? "v1" : "v2", tiles, users, seconds, oldFirst ? v1 : v2);
            run(oldFirst ? "v2" : "v1", tiles, users, seconds, oldFirst ? v2 : v1);
        }
        print("z" + z, "v1", v1);
        print("z" + z, "v2", v2);
    }

    static void run(String version, List<Tile> tiles, int users, int seconds, Result into) throws Exception {
        AtomicInteger next = new AtomicInteger();
        long start = System.nanoTime(), end = start + seconds * 1_000_000_000L;
        try (var pool = Executors.newFixedThreadPool(users)) {
            for (int u = 0; u < users; u++) {
                pool.submit(() -> {
                    while (System.nanoTime() < end) {
                        Tile t = tiles.get(next.getAndIncrement() % tiles.size());
                        long t0 = System.nanoTime();
                        try {
                            HttpResponse<byte[]> res = get(version, t);
                            into.add((System.nanoTime() - t0) / 1e6, res.body().length,
                                    features(res));
                        } catch (Exception e) {
                            into.failed.incrementAndGet();
                        }
                    }
                });
            }
        }
        into.seconds += (System.nanoTime() - start) / 1e9;
    }

    static HttpResponse<byte[]> get(String version, Tile t) throws Exception {
        URI uri = URI.create(base + "/tiles/" + version + "/" + t.z() + "/" + t.x() + "/" + t.y() + ".mvt?layer=FACILITY");
        HttpResponse<byte[]> res = CLIENT.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60)).build(), HttpResponse.BodyHandlers.ofByteArray());
        if (res.statusCode() != 200) {
            throw new IllegalStateException("HTTP " + res.statusCode() + " " + uri);
        }
        return res;
    }

    static long features(HttpResponse<byte[]> res) {
        return Long.parseLong(res.headers().firstValue("X-Feature-Count").orElseThrow());
    }

    static void header(String title) {
        System.out.println(title + "\ntiles | version | requests | failed | req/s | p50 ms | p95 ms | avg bytes | avg points or cells");
    }

    static void print(String tiles, String version, Result r) {
        List<Double> s = new ArrayList<>(r.ms);
        Collections.sort(s);
        int n = Math.max(1, s.size());
        System.out.printf(Locale.ROOT, "%s | %s | %d | %d | %.1f | %.2f | %.2f | %d | %d%n", tiles, version, s.size(), r.failed.get(),
                s.size() / r.seconds, at(s, 0.50), at(s, 0.95), r.bytes / n, r.features / n);
    }

    static double at(List<Double> sorted, double p) {
        return sorted.isEmpty() ? Double.NaN : sorted.get((int) Math.min(sorted.size() - 1, Math.ceil(sorted.size() * p) - 1));
    }
}
