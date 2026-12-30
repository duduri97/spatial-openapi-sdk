import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The same questions to the old and the new version, on the same database, taking turns.
 *   java loadtest/feature/FeatureBenchmark.java <old url> <new url> <API key> <id of row 900,000>
 * Each question is asked by one user for up to SECONDS or MOST times per round. The first round does not count.
 */
public class FeatureBenchmark {

    record Question(String name, String oldPath, String newPath) {}

    static final int ROUNDS = 3, MOST = 150;
    static final double SECONDS = 1.5;
    static final Pattern RETURNED = Pattern.compile("\"(?:numberReturned|count)\":(\\d+)");
    static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    public static void main(String[] args) throws Exception {
        String items = "/openapi/ogc/collections/spatial-features/items?limit=50";
        List<Question> questions = new ArrayList<>(List.of(
                same("list, no box", items),
                same("list, half the country", items + "&bbox=126.5,35.5,128.5,37.5"),
                new Question("list, half the country, next page", items + "&bbox=126.5,35.5,128.5,37.5&offset=50", items + "&bbox=126.5,35.5,128.5,37.5&after=" + args[3]),
                same("list, a town", items + "&bbox=126.98,37.53,127.02,37.57"),
                same("list, a few streets", items + "&bbox=127.700,36.900,127.704,36.904"),
                same("list, nothing there (sea)", items + "&bbox=124.2,36.0,124.9,36.8"),
                // Same SQL as the small boxes above. Does the database still use a plan made for small ones?
                new Question("list, many small boxes, next page", items + "&bbox=127.700,36.900,127.704,36.904&offset=1", items + "&bbox=127.700,36.900,127.704,36.904&after=" + args[3]),
                new Question("list, half the country again, next page", items + "&bbox=126.5,35.5,128.5,37.5&offset=50", items + "&bbox=126.5,35.5,128.5,37.5&after=" + args[3]),
                new Question("list, page after row 900,000", items + "&offset=900000", items + "&after=" + args[3])));
        questions.add(same("nearby, busy, 50000 m, one layer", "/openapi/v1/features/nearby?lon=127.0&lat=37.55&radiusMeters=50000&layer=FACILITY"));
        for (String place : List.of("busy 127.0 37.55", "quiet 127.7 36.9")) {
            String[] p = place.split(" ");
            for (int radius : List.of(500, 3000, 50000)) {
                questions.add(same("nearby, " + p[0] + ", " + radius + " m", "/openapi/v1/features/nearby?lon=" + p[1] + "&lat=" + p[2] + "&radiusMeters=" + radius));
            }
        }

        System.out.println("question | version | asked | rows in answer | KB | p50 ms | p95 ms | p50 ms in the warm-up | failed");
        for (Question q : questions) {
            Result[] results = {new Result(), new Result()}, warmUp = {new Result(), new Result()};
            for (int round = 0; round <= ROUNDS; round++) {
                for (int turn = 0; turn < 2; turn++) {
                    int version = (round + turn) % 2;
                    ask(args[version] + (version == 0 ? q.oldPath() : q.newPath()), args[2], (round == 0 ? warmUp : results)[version]);
                }
            }
            print(q.name(), "old", results[0], warmUp[0]);
            print(q.name(), "new", results[1], warmUp[1]);
        }
    }

    static Question same(String name, String path) {
        return new Question(name, path, path);
    }

    static class Result {
        final List<Double> ms = new ArrayList<>();
        String rows = "-";
        long bytes;
        int failed;
    }

    static void ask(String url, String key, Result into) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).header("X-API-Key", key).timeout(Duration.ofSeconds(60)).build();
        long end = System.nanoTime() + (long) (SECONDS * 1e9);
        for (int i = 0; i < MOST && (i == 0 || System.nanoTime() < end); i++) {
            long start = System.nanoTime();
            HttpResponse<byte[]> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofByteArray());
            double ms = (System.nanoTime() - start) / 1e6;
            if (response.statusCode() != 200) {
                into.failed++;
                continue;
            }
            into.ms.add(ms);
            into.bytes = response.body().length;
            // Both fields come before the features, so the first 400 bytes are enough.
            Matcher m = RETURNED.matcher(new String(Arrays.copyOf(response.body(), Math.min(400, response.body().length))));
            into.rows = m.find() ? m.group(1) : "?";
        }
    }

    static void print(String question, String version, Result r, Result warmUp) {
        double[] v = r.ms.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        System.out.printf(Locale.ROOT, "%s | %s | %d | %s | %.1f | %.2f | %.2f | %.2f | %d%n",
                question, version, v.length, r.rows, r.bytes / 1024.0, at(v, 0.5), at(v, 0.95),
                at(warmUp.ms.stream().mapToDouble(Double::doubleValue).sorted().toArray(), 0.5), r.failed + warmUp.failed);
    }

    static double at(double[] sorted, double p) {
        return sorted.length == 0 ? Double.NaN : sorted[Math.max(0, (int) Math.ceil(sorted.length * p) - 1)];
    }
}
