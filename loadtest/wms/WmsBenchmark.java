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
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

/**
 * Map pictures, clicks and old tiles over a million points, asked from servers with different versions or settings
 * on the same database, taking turns.
 *   java loadtest/wms/WmsBenchmark.java speed before=http://localhost:8081 live=http://localhost:8082 ...
 *   java loadtest/wms/WmsBenchmark.java crowd before=http://localhost:8091 ...
 * Every picture is moved by a pixel or so, or the second one would come from the server's cache.
 */
public class WmsBenchmark {

    static final int ROUNDS = 3, MOST = 40;
    static final double SECONDS = 1.5;
    static final double EARTH = 6378137;
    static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    static final AtomicInteger COUNTER = new AtomicInteger();

    static class Result {
        final List<Double> ms = new ArrayList<>();
        long bytes;
        int failed;
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> servers = new LinkedHashMap<>();
        for (int i = 1; i < args.length; i++) {
            servers.put(args[i].split("=", 2)[0], args[i].split("=", 2)[1]);
        }
        if ("crowd".equals(args[0])) {
            crowd(servers);
        } else {
            speed(servers);
        }
    }

    static void speed(Map<String, String> servers) throws Exception {
        Map<String, IntFunction<String>> questions = new LinkedHashMap<>();
        questions.put("picture, town 2.4 km", i -> picture(127.0, 37.55, 2_446, i));
        questions.put("picture, town 2.4 km, few points", i -> picture(128.6, 37.2, 2_446, i));
        questions.put("picture, sea", i -> picture(124.5, 36.4, 2_446, i));
        questions.put("picture, city 20 km", i -> picture(127.0, 37.55, 19_568, i));
        questions.put("picture, provinces 157 km", i -> picture(127.0, 37.4, 156_543, i));
        questions.put("picture, country 626 km", i -> picture(127.75, 36.25, 626_172, i));
        questions.put("click, busy place", i -> click(127.0, 37.55, 2_446, i));
        questions.put("click, quiet place", i -> click(128.6, 37.2, 2_446, i));
        questions.put("click, country 626 km", i -> click(127.75, 36.25, 626_172, i));
        questions.put("tile v1, zoom 14", i -> tile(14, 127.0 + i % 5 * 0.022, 37.55));
        questions.put("tile v1, zoom 11", i -> tile(11, 127.0 + i % 3 * 0.176, 37.55));
        questions.put("tile v1, zoom 8", i -> tile(8, 127.0 + i % 2 * 1.41, 37.4));

        System.out.println("question | server | asked | p50 ms | p95 ms | average KB | failed");
        List<String> names = List.copyOf(servers.keySet());
        for (var question : questions.entrySet()) {
            Map<String, Result> results = new TreeMap<>();
            for (int round = 0; round <= ROUNDS; round++) {
                for (int turn = 0; turn < names.size(); turn++) {
                    String name = names.get((round + turn) % names.size());
                    Result into = round == 0 ? new Result() : results.computeIfAbsent(name, n -> new Result());
                    long end = System.nanoTime() + (long) (SECONDS * 1e9);
                    for (int i = 0; i < MOST && (i == 0 || System.nanoTime() < end); i++) {
                        ask(servers.get(name) + question.getValue().apply(COUNTER.incrementAndGet()), into);
                    }
                }
            }
            for (String name : names) {
                Result r = results.get(name);
                System.out.printf(Locale.ROOT, "%s | %s | %d | %.1f | %.1f | %d | %d%n", question.getKey(), name,
                        r.ms.size(), at(r, 0.5), at(r, 0.95), r.bytes / 1024 / Math.max(1, r.ms.size()), r.failed);
            }
        }
    }

    /** Can a server with little memory do it at all? */
    static void crowd(Map<String, String> servers) throws Exception {
        System.out.println("question | server | answers | slowest ms");
        for (var server : servers.entrySet()) {
            together(server, "1 picture of the country", 1, i -> picture(127.75, 36.25, 626_172, i));
            together(server, "8 different wide pictures", 8, i -> picture(127.0, 37.4, 156_543, i));
            together(server, "24 different wide pictures", 24, i -> picture(127.0, 37.4, 156_543, i));
            together(server, "24 times the same wide picture", 24, i -> picture(127.0, 37.4, 156_543, 1_000_000));
            together(server, "a small picture afterwards", 1, i -> picture(127.0, 37.55, 2_446, i));
        }
    }

    static void together(Map.Entry<String, String> server, String name, int users, IntFunction<String> question) throws Exception {
        Map<Integer, Integer> answers = new TreeMap<>();
        long start = System.nanoTime();
        try (var threads = Executors.newFixedThreadPool(users)) {
            List<Future<Integer>> all = new ArrayList<>();
            for (int i = 0; i < users; i++) {
                all.add(threads.submit(() -> ask(server.getValue() + question.apply(COUNTER.incrementAndGet()), new Result())));
            }
            for (Future<Integer> one : all) {
                answers.merge(one.get(), 1, Integer::sum);
            }
        }
        System.out.printf(Locale.ROOT, "%s | %s | %s | %.0f%n", name, server.getKey(), answers, (System.nanoTime() - start) / 1e6);
    }

    /** 512 pixels, `meters` wide in EPSG:3857. */
    static String box(double lon, double lat, double meters, int move) {
        double pixel = meters / 512;
        double x = EARTH * Math.toRadians(lon) - meters / 2 + pixel * (move % 40) * 1.01;
        double y = EARTH * Math.log(Math.tan(Math.PI / 4 + Math.toRadians(lat) / 2)) - meters / 2 + pixel * (move / 40 % 40) * 1.01;
        return "&CRS=EPSG:3857&WIDTH=512&HEIGHT=512&BBOX=" + x + "," + y + "," + (x + meters) + "," + (y + meters);
    }

    static String picture(double lon, double lat, double meters, int move) {
        return "/geoserver/spatial/wms?REQUEST=GetMap&LAYERS=spatial:spatial_features" + box(lon, lat, meters, move);
    }

    static String click(double lon, double lat, double meters, int move) {
        return "/geoserver/spatial/wms?REQUEST=GetFeatureInfo&I=256&J=256&LAYERS=spatial:spatial_features" + box(lon, lat, meters, move);
    }

    static String tile(int z, double lon, double lat) {
        int n = 1 << z;
        double r = Math.toRadians(lat);
        return "/tiles/v1/" + z + "/" + (int) ((lon + 180) / 360 * n) + "/"
                + (int) ((1 - Math.log(Math.tan(r) + 1 / Math.cos(r)) / Math.PI) / 2 * n) + ".mvt";
    }

    /** The HTTP status, or 0 if there was no answer. */
    static int ask(String url, Result into) {
        long start = System.nanoTime();
        try {
            HttpResponse<byte[]> response = CLIENT.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60)).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() == 200) {
                into.ms.add((System.nanoTime() - start) / 1e6);
                into.bytes += response.body().length;
            } else {
                into.failed++;
            }
            return response.statusCode();
        } catch (Exception ex) {
            into.failed++;
            return 0;
        }
    }

    static double at(Result r, double p) {
        double[] sorted = r.ms.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        return sorted.length == 0 ? Double.NaN : sorted[Math.max(0, (int) Math.ceil(sorted.length * p) - 1)];
    }
}
