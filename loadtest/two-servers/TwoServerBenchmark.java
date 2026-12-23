import java.io.IOException;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Do two servers together keep the call limits of one API key? Requests go to the servers in turn.
 *   java loadtest/two-servers/TwoServerBenchmark.java limits "before, round 1" http://localhost:8080 http://localhost:8081
 *   With -Dtrace=day.csv the day test also writes every request, to replay it later.
 *   java loadtest/two-servers/TwoServerBenchmark.java cost   "before, round 1" http://localhost:8080 http://localhost:8081
 *
 * limits: the servers run with the default 50 calls a second, 100 at once.
 *   burst: 300 requests a second for 10 seconds. One server would allow 100 + 50 x 10 = 600.
 *   day:   600 requests, slow enough for the limit per second, with a key for 200 a day.
 * cost: the servers run with limits nobody reaches. 8 people, each asks again as soon as the answer is here,
 *   all with one key or each with their own.
 */
public class TwoServerBenchmark {

    /** `at` counts from the start of its test, in milliseconds. */
    record Answer(double at, int server, int status, double ms) {}

    record Key(long id, String value) {}

    static final int BURST_PER_SECOND = 300, BURST_SECONDS = 10, DAY_QUOTA = 200, DAY_CALLS = 600, DAY_PER_SECOND = 40;
    static final int PEOPLE = 8, COST_SECONDS = 8, WARM_UP_SECONDS = 4;
    static final int MOST = 100_000;
    static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
    static List<String> servers;

    public static void main(String[] args) throws Exception {
        String label = args[1];
        servers = List.of(args).subList(2, args.length);
        if (args[0].equals("limits")) {
            askSteadily(newKey(MOST), 100, 40);
            limit(label, "burst", MOST, BURST_PER_SECOND * BURST_SECONDS, BURST_PER_SECOND);
            limit(label, "day", DAY_QUOTA, DAY_CALLS, DAY_PER_SECOND);
        } else {
            Key one = newKey(MOST);
            List<Key> own = new ArrayList<>();
            for (int i = 0; i < PEOPLE; i++) {
                own.add(newKey(MOST));
            }
            askNonStop(own, WARM_UP_SECONDS);
            askNonStop(Collections.nCopies(PEOPLE, newKey(MOST)), WARM_UP_SECONDS);
            cost(label, "one key", Collections.nCopies(PEOPLE, one));
            cost(label, "own keys", own);
        }
    }

    static void limit(String label, String name, int quota, int calls, int perSecond) throws Exception {
        Key key = newKey(quota);
        List<Answer> answers = askSteadily(key, calls, perSecond);
        if (name.equals("day") && System.getProperty("trace") != null) {
            Files.write(Path.of(System.getProperty("trace")), answers.stream().sorted((a, b) -> Double.compare(a.at(), b.at()))
                    .map(a -> String.format(Locale.ROOT, "%.0f,%d,%d,%.1f", a.at(), a.server(), a.status(), a.ms())).toList());
        }
        long allowed = answers.stream().filter(a -> a.status() == 200).count();
        long refused = answers.stream().filter(a -> a.status() == 429).count();
        Thread.sleep(6_000); // the servers save their usage every 2 seconds
        System.out.printf(Locale.ROOT, "%s | %s | sent %d | allowed %d | refused %d | other %d | saved usage %d | p50 %.1f ms | p95 %.1f ms%n",
                label, name, answers.size(), allowed, refused, answers.size() - allowed - refused, savedUsage(key), at(answers, 0.5), at(answers, 0.95));
    }

    static void cost(String label, String name, List<Key> keys) throws Exception {
        List<Answer> answers = askNonStop(keys, COST_SECONDS);
        long failed = answers.stream().filter(a -> a.status() != 200).count();
        System.out.printf(Locale.ROOT, "%s | %s | %d a second | failed %d | p50 %.2f ms | p95 %.2f ms%n",
                label, name, answers.size() / COST_SECONDS, failed, at(answers, 0.5), at(answers, 0.95));
    }

    /** Sends on time even when answers are late. */
    static List<Answer> askSteadily(Key key, int calls, int perSecond) throws Exception {
        List<Answer> answers = Collections.synchronizedList(new ArrayList<>());
        long start = System.nanoTime();
        try (var people = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < calls; i++) {
                long early = start + i * 1_000_000_000L / perSecond - System.nanoTime();
                if (early > 0) {
                    Thread.sleep(Duration.ofNanos(early));
                }
                int server = i % servers.size();
                people.submit(() -> answers.add(ask(server, key, start)));
            }
        }
        return answers;
    }

    static List<Answer> askNonStop(List<Key> keys, int seconds) {
        List<Answer> answers = Collections.synchronizedList(new ArrayList<>());
        long start = System.nanoTime(), end = start + seconds * 1_000_000_000L;
        AtomicInteger next = new AtomicInteger();
        try (var people = Executors.newFixedThreadPool(keys.size())) {
            for (Key key : keys) {
                people.submit(() -> {
                    while (System.nanoTime() < end) {
                        answers.add(ask(next.getAndIncrement() % servers.size(), key, start));
                    }
                });
            }
        }
        return answers;
    }

    static Answer ask(int server, Key key, long start) {
        long sent = System.nanoTime();
        double at = (sent - start) / 1e6;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(servers.get(server) + "/openapi/v1/transform?x=126.978&y=37.5665"))
                    .header("X-API-Key", key.value()).timeout(Duration.ofSeconds(20)).build();
            int status = CLIENT.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            return new Answer(at, server, status, (System.nanoTime() - sent) / 1e6);
        } catch (IOException ex) {
            return new Answer(at, server, 0, (System.nanoTime() - sent) / 1e6);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new Answer(at, server, 0, 0);
        }
    }

    static Key newKey(int quota) throws Exception {
        String made = post("/api/v1/keys/apply", "{\"applicationName\":\"bench\",\"ownerName\":\"bench\",\"dailyQuota\":" + quota + "}");
        Key key = new Key(Long.parseLong(find(made, "\"id\":(\\d+)")), find(made, "\"keyValue\":\"([^\"]+)\""));
        post("/api/v1/keys/" + key.id() + "/approve", "");
        return key;
    }

    static String post(String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(servers.getFirst() + path)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 300) {
            throw new IllegalStateException(path + " answered " + response.statusCode());
        }
        return response.body();
    }

    static long savedUsage(Key key) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(servers.getFirst() + "/api/v1/metrics/summary")).build();
        String all = CLIENT.send(request, HttpResponse.BodyHandlers.ofString()).body();
        Matcher row = Pattern.compile("\\{[^{}]*\"apiKey\":\"key#" + key.id() + ":[^{}]*}").matcher(all);
        long sum = 0;
        while (row.find()) {
            sum += Long.parseLong(find(row.group(), "\"requestCount\":(\\d+)"));
        }
        return sum;
    }

    static String find(String text, String pattern) {
        Matcher m = Pattern.compile(pattern).matcher(text);
        if (!m.find()) {
            throw new IllegalStateException("No " + pattern);
        }
        return m.group(1);
    }

    static double at(List<Answer> answers, double p) {
        double[] v = answers.stream().mapToDouble(Answer::ms).sorted().toArray();
        return v.length == 0 ? Double.NaN : v[(int) Math.min(v.length - 1, Math.max(0, Math.ceil(v.length * p) - 1))];
    }
}
