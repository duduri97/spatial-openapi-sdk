import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * How many of a million points are inside this polygon? The same question to servers that search in different ways,
 * on the same database, taking turns.
 *   java loadtest/analysis/WithinBenchmark.java <API key> box=http://localhost:8081 whole=http://localhost:8082 ...
 * One user asks for up to SECONDS or MOST times per round. The first round does not count. Then USERS ask at the same time.
 */
public class WithinBenchmark {

    static final int ROUNDS = 3, MOST = 60;
    static final int USERS = 8;
    static final double SECONDS = 1.5, TOGETHER_SECONDS = 5;
    static final Pattern MATCHED = Pattern.compile("\"matched\":(\\d+)");
    static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    static class Result {
        final List<Double> ms = new ArrayList<>();
        String matched = "-";
        int failed;
    }

    public static void main(String[] args) throws Exception {
        // Shapes made from formulas, no real boundary. plans.sql makes the same ones.
        Map<String, String> shapes = new LinkedHashMap<>();
        shapes.put("town, 4 corners", "[126.98,37.53],[127.02,37.53],[127.02,37.57],[126.98,37.57],[126.98,37.53]");
        shapes.put("city, 500 corners", jagged(127.0, 37.55, 0.12, 500));
        shapes.put("wide, 5,000 corners", jagged(127.0, 37.4, 0.38, 5_000));
        shapes.put("wide, 50 corners", jagged(127.0, 37.4, 0.38, 50));
        shapes.put("thin diagonal, 4 corners", "[126.60,37.00],[126.62,37.00],[127.50,37.80],[127.48,37.80],[126.60,37.00]");
        shapes.put("sea, 500 corners", jagged(124.5, 36.4, 0.12, 500));

        oneUser(shapes, args);
        together(shapes, args);

        // From which size on is it worth cutting the polygon? A square has nothing to gain, a diagonal has the most.
        Map<String, String> sizes = new LinkedHashMap<>();
        for (double side : new double[]{0.04, 0.07, 0.1, 0.15, 0.2, 0.3}) {
            double w = 127.0 - side / 2, s = 37.55 - side / 2, e = w + side, n = s + side, t = side / 20;
            sizes.put("square " + side, ring(w, s, e, s, e, n, w, n, w, s));
            sizes.put("jagged " + side, jagged(127.0, 37.55, side / 2.3, 500));
            sizes.put("diagonal " + side, ring(w, s, w + t, s, e, n, e - t, n, w, s));
            sizes.put("jagged at sea " + side, jagged(124.5, 36.4, side / 2.3, 500));
        }
        System.out.println("### by size: side of the box in degrees");
        oneUser(sizes, Stream.of(args).filter(arg -> !arg.startsWith("box=")).toArray(String[]::new));
    }

    static String ring(double... numbers) {
        return IntStream.range(0, numbers.length / 2).mapToObj(i -> "[" + numbers[2 * i] + "," + numbers[2 * i + 1] + "]").collect(Collectors.joining(","));
    }

    static void oneUser(Map<String, String> shapes, String[] args) throws Exception {
        System.out.println("area | search | asked | points inside | p50 ms | p95 ms | p50 ms in the warm-up | failed");
        for (var shape : shapes.entrySet()) {
            String body = "{\"geometry\":{\"type\":\"Polygon\",\"coordinates\":[[" + shape.getValue() + "]]}}";
            Result[] results = new Result[args.length - 1], warmUp = new Result[args.length - 1];
            for (int i = 0; i < results.length; i++) {
                results[i] = new Result();
                warmUp[i] = new Result();
            }
            for (int round = 0; round <= ROUNDS; round++) {
                for (int turn = 0; turn < results.length; turn++) {
                    int i = (round + turn) % results.length;
                    ask(args[i + 1].split("=", 2)[1], args[0], body, (round == 0 ? warmUp : results)[i],
                            System.nanoTime() + (long) (SECONDS * 1e9), MOST);
                }
            }
            for (int i = 0; i < results.length; i++) {
                Result r = results[i];
                System.out.printf(Locale.ROOT, "%s | %s | %d | %s | %.2f | %.2f | %.2f | %d%n", shape.getKey(), args[i + 1].split("=")[0],
                        r.ms.size(), r.matched, at(r, 0.5), at(r, 0.95), at(warmUp[i], 0.5), r.failed + warmUp[i].failed);
            }
        }

    }

    static void together(Map<String, String> shapes, String[] args) throws Exception {
        System.out.println("### " + USERS + " users at the same time (each server calculates two at a time)");
        System.out.println("area | search | answers per second | p50 ms | p95 ms | failed");
        for (String name : List.of("town, 4 corners", "city, 500 corners", "wide, 5,000 corners")) {
            String body = "{\"geometry\":{\"type\":\"Polygon\",\"coordinates\":[[" + shapes.get(name) + "]]}}";
            for (int i = 1; i < args.length; i++) {
                String server = args[i].split("=", 2)[1];
                Result all = new Result();
                long start = System.nanoTime(), end = start + (long) (TOGETHER_SECONDS * 1e9);
                try (var users = Executors.newFixedThreadPool(USERS)) {
                    for (int user = 0; user < USERS; user++) {
                        users.submit(() -> {
                            Result mine = new Result();
                            ask(server, args[0], body, mine, end, Integer.MAX_VALUE);
                            synchronized (all) {
                                all.ms.addAll(mine.ms);
                                all.failed += mine.failed;
                            }
                            return null;
                        });
                    }
                }
                double seconds = (System.nanoTime() - start) / 1e9;
                System.out.printf(Locale.ROOT, "%s | %s | %.1f | %.2f | %.2f | %d%n", name, args[i].split("=")[0],
                        all.ms.size() / seconds, at(all, 0.5), at(all, 0.95), all.failed);
            }
        }
    }

    /** A circle with waves on it. Every ray from the middle crosses it once, so it never crosses itself. */
    static String jagged(double lon, double lat, double radius, int corners) {
        StringBuilder ring = new StringBuilder();
        for (int i = 0; i <= corners; i++) {
            double angle = 2 * Math.PI * (i % corners) / corners;
            double r = radius * (1 + 0.1 * Math.sin(40 * angle) + 0.05 * Math.sin(97 * angle));
            ring.append(i == 0 ? "[" : ",[").append(lon + r * Math.cos(angle)).append(',').append(lat + r * Math.sin(angle)).append(']');
        }
        return ring.toString();
    }

    static void ask(String server, String key, String body, Result into, long end, int most) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(server + "/openapi/v1/analysis/features-within")).timeout(Duration.ofSeconds(60))
                .header("X-API-Key", key).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        for (int i = 0; i < most && (i == 0 || System.nanoTime() < end); i++) {
            long start = System.nanoTime();
            HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                into.failed++;
                into.matched = response.statusCode() + "";
                continue;
            }
            into.ms.add((System.nanoTime() - start) / 1e6);
            Matcher m = MATCHED.matcher(response.body());
            into.matched = m.find() ? m.group(1) : "?";
        }
    }

    static double at(Result r, double p) {
        double[] sorted = r.ms.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        return sorted.length == 0 ? Double.NaN : sorted[Math.max(0, (int) Math.ceil(sorted.length * p) - 1)];
    }
}
