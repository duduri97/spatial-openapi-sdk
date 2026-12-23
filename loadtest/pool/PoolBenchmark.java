import java.io.IOException;
import java.io.PrintWriter;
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
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToDoubleFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Do a few slow requests make everybody else wait for a DB connection?
 *   java loadtest/pool/PoolBenchmark.java http://localhost:8080 tiles.csv 10 trace.csv     (csv lines: z,x,y)
 * The API must run with spatial.server-timing.enabled=true. The third argument is only the pool size to print.
 *
 * Small: 4 people look at neighbourhood tiles (z14, /tiles/v2), one request every 50 ms each.
 * Wide: 12 people look at whole provinces (z8), one request every 500 ms each, through v1 or v2.
 * A person never sends the next request before the last one is answered.
 */
public class PoolBenchmark {

    record Tile(int z, int x, int y) {}

    /** Milliseconds; `at` counts from the start of its round. */
    record Call(String mode, int round, String kind, double at, double total, double waited, double hold, double app, boolean ok) {}

    static final int SMALL_USERS = 4, SMALL_EVERY_MS = 50, WIDE_USERS = 12, WIDE_EVERY_MS = 500, ROUNDS = 2;
    static final Pattern TIMING = Pattern.compile("db-wait;dur=([0-9.]+), db-hold;dur=([0-9.]+), app;dur=([0-9.]+)");
    static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
    static final List<Call> CALLS = Collections.synchronizedList(new ArrayList<>());
    static String base;
    static List<Tile> small, wide;

    public static void main(String[] args) throws Exception {
        base = args[0].replaceAll("/+$", "");
        List<Tile> all = Files.readAllLines(Path.of(args[1])).stream().map(line -> line.trim().split(","))
                .map(p -> new Tile(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]))).toList();
        small = all.stream().filter(t -> t.z() == 14).toList();
        wide = all.stream().filter(t -> t.z() == 8).toList();

        run("alone", 0, 2);
        run("v2", 0, 2);
        run("v1", 0, 3);
        CALLS.clear();
        for (int r = 1; r <= ROUNDS; r++) {
            run("alone", r, 5);
            run(r % 2 == 1 ? "v1" : "v2", r, 10);
            run(r % 2 == 1 ? "v2" : "v1", r, 10);
        }

        System.out.println("### pool of " + args[2] + " connections");
        System.out.println("wide requests | kind | round | answered | failed | total p50 | total p95 | total max | wait p50 | wait p95 | hold p50 | hold p95 | waited over 100 ms");
        for (String mode : List.of("alone", "v1", "v2")) {
            for (String kind : mode.equals("alone") ? List.of("small") : List.of("small", "wide")) {
                for (int r = 1; r <= ROUNDS; r++) {
                    print(mode, kind, r);
                }
            }
        }
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(Path.of(args[3])))) {
            out.println("mode,round,kind,at,total,wait,hold,app,ok");
            CALLS.stream().sorted((a, b) -> Double.compare(a.at(), b.at())).forEach(c -> out.printf(Locale.ROOT, "%s,%d,%s,%.1f,%.1f,%.2f,%.2f,%.2f,%s%n",
                    c.mode(), c.round(), c.kind(), c.at(), c.total(), c.waited(), c.hold(), c.app(), c.ok()));
        }
    }

    /** mode: "alone" (no wide requests), "v1" or "v2" (how the wide ones are served). */
    static void run(String mode, int round, int seconds) {
        AtomicInteger nextSmall = new AtomicInteger(), nextWide = new AtomicInteger();
        long start = System.nanoTime(), end = start + seconds * 1_000_000_000L;
        try (var people = Executors.newFixedThreadPool(SMALL_USERS + WIDE_USERS)) {
            for (int u = 0; u < SMALL_USERS; u++) {
                int offset = u * SMALL_EVERY_MS / SMALL_USERS;
                people.submit(() -> person(mode, round, "small", "v2", small, nextSmall, start, end, offset, SMALL_EVERY_MS));
            }
            for (int u = 0; u < WIDE_USERS && !mode.equals("alone"); u++) {
                int offset = u * WIDE_EVERY_MS / WIDE_USERS;
                people.submit(() -> person(mode, round, "wide", mode, wide, nextWide, start, end, offset, WIDE_EVERY_MS));
            }
        }
    }

    static void person(String mode, int round, String kind, String version, List<Tile> tiles, AtomicInteger next,
            long start, long end, int offsetMs, int everyMs) {
        long due = start + offsetMs * 1_000_000L;
        try {
            while (true) {
                long early = due - System.nanoTime();
                if (early > 0) {
                    Thread.sleep(Duration.ofNanos(early));
                }
                long sent = System.nanoTime();
                if (sent >= end) {
                    return;
                }
                CALLS.add(call(mode, round, kind, version, tiles.get(next.getAndIncrement() % tiles.size()), start, sent));
                due = Math.max(due + everyMs * 1_000_000L, System.nanoTime());
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    static Call call(String mode, int round, String kind, String version, Tile t, long start, long sent) throws InterruptedException {
        double at = (sent - start) / 1e6;
        try {
            URI uri = URI.create(base + "/tiles/" + version + "/" + t.z() + "/" + t.x() + "/" + t.y() + ".mvt?layer=FACILITY");
            HttpResponse<byte[]> res = CLIENT.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60)).build(), HttpResponse.BodyHandlers.ofByteArray());
            double total = (System.nanoTime() - sent) / 1e6;
            Matcher m = TIMING.matcher(res.headers().firstValue("Server-Timing").orElse(""));
            if (res.statusCode() == 200 && m.find()) {
                return new Call(mode, round, kind, at, total, Double.parseDouble(m.group(1)), Double.parseDouble(m.group(2)), Double.parseDouble(m.group(3)), true);
            }
            return new Call(mode, round, kind, at, total, 0, 0, 0, false);
        } catch (IOException ex) {
            return new Call(mode, round, kind, at, (System.nanoTime() - sent) / 1e6, 0, 0, 0, false);
        }
    }

    static void print(String mode, String kind, int round) {
        List<Call> calls = CALLS.stream().filter(c -> c.mode().equals(mode) && c.kind().equals(kind) && c.round() == round).toList();
        List<Call> ok = calls.stream().filter(Call::ok).toList();
        long late = ok.stream().filter(c -> c.waited() > 100).count();
        System.out.printf(Locale.ROOT, "%s | %s | %d | %d | %d | %.1f | %.1f | %.1f | %.1f | %.1f | %.1f | %.1f | %d%n", mode, kind, round, ok.size(), calls.size() - ok.size(),
                at(ok, Call::total, 0.5), at(ok, Call::total, 0.95), at(ok, Call::total, 1), at(ok, Call::waited, 0.5), at(ok, Call::waited, 0.95),
                at(ok, Call::hold, 0.5), at(ok, Call::hold, 0.95), late);
    }

    static double at(List<Call> calls, ToDoubleFunction<Call> what, double p) {
        double[] v = calls.stream().mapToDouble(what).sorted().toArray();
        return v.length == 0 ? Double.NaN : v[(int) Math.min(v.length - 1, Math.max(0, Math.ceil(v.length * p) - 1))];
    }
}
