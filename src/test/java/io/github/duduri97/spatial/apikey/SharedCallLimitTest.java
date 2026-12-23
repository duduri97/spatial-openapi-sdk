package io.github.duduri97.spatial.apikey;

import io.github.duduri97.spatial.apikey.CallLimiter.Decision;
import io.github.duduri97.spatial.metrics.ApiUsageMetricsService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/** Two limiters on one database stand for two servers. Needs PostgreSQL, so it runs only where POSTGIS_TEST=true (CI). */
@SpringBootTest
@ActiveProfiles("postgres")
@EnabledIfEnvironmentVariable(named = "POSTGIS_TEST", matches = "true")
class SharedCallLimitTest {

    private static final int THREADS = 8;

    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private TransactionTemplate transaction;
    @Autowired
    private CallLimiter configured;
    @Autowired
    private ApiUsageMetricsService usage;

    private final String key = "test-" + UUID.randomUUID();

    @Test
    void thePostgresProfileCountsInTheDatabase() {
        assertThat(configured).isInstanceOf(PostgresCallLimiter.class);
    }

    @Test
    void twoServersTogetherAllowExactlyTheDailyQuota() throws Exception {
        Map<Decision, Integer> answers = callFromTwoServers(100_000, 100_000, 100, 400);
        assertThat(answers).containsEntry(Decision.ALLOWED, 100).containsEntry(Decision.DAILY_QUOTA_USED, 300);
    }

    @Test
    void twoServersTogetherAllowOneBurst() throws Exception {
        long start = System.nanoTime();
        Map<Decision, Integer> answers = callFromTwoServers(1, 30, 10_000, 200);
        int refilled = (int) ((System.nanoTime() - start) / 1_000_000_000L) + 1;
        assertThat(answers.get(Decision.ALLOWED)).isBetween(30, 30 + refilled);
        assertThat(answers).doesNotContainKey(Decision.DAILY_QUOTA_USED);
    }

    /** Found by the two server benchmark: 2 of these were refused although nothing was used up. */
    @Test
    void refusesNobodyWhenTheFirstCallsOfAKeyComeTogether() throws Exception {
        List<PostgresCallLimiter> servers = List.of(server(1_000, 1_000), server(1_000, 1_000));
        try (var threads = Executors.newFixedThreadPool(THREADS)) {
            for (int k = 0; k < 100; k++) {
                String newKey = "first-" + UUID.randomUUID();
                List<Callable<Decision>> calls = new ArrayList<>();
                for (int i = 0; i < THREADS; i++) {
                    PostgresCallLimiter one = servers.get(i % 2);
                    calls.add(() -> one.tryAcquire(newKey, 1_000));
                }
                for (Future<Decision> answer : threads.invokeAll(calls)) {
                    assertThat(answer.get()).isEqualTo(Decision.ALLOWED);
                }
            }
        }
    }

    @Test
    void refillsAsTimePasses() throws Exception {
        PostgresCallLimiter limiter = server(10, 1);
        assertThat(limiter.tryAcquire(key, 100)).isEqualTo(Decision.ALLOWED);
        Thread.sleep(150);
        assertThat(limiter.tryAcquire(key, 100)).isEqualTo(Decision.ALLOWED);
    }

    @Test
    void goesOnFromTheSavedUsageWhenItsOwnRowIsGone() {
        for (int i = 0; i < 4; i++) {
            usage.recordAfterQuotaConsumed(key, "/openapi/v1/transform", 1, false);
        }
        usage.flushPending();
        PostgresCallLimiter limiter = server(100, 100);
        assertThat(limiter.tryAcquire(key, 5)).isEqualTo(Decision.ALLOWED);
        assertThat(limiter.tryAcquire(key, 5)).isEqualTo(Decision.DAILY_QUOTA_USED);
    }

    @Test
    void startsANewCountOnANewDay() {
        PostgresCallLimiter limiter = server(100, 100);
        assertThat(limiter.tryAcquire(key, 1)).isEqualTo(Decision.ALLOWED);
        assertThat(limiter.tryAcquire(key, 1)).isEqualTo(Decision.DAILY_QUOTA_USED);
        jdbc.sql("UPDATE api_call_limits SET usage_date = usage_date - 1 WHERE api_key = :key").param("key", key).update();
        assertThat(limiter.tryAcquire(key, 1)).isEqualTo(Decision.ALLOWED);
    }

    private PostgresCallLimiter server(double perSecond, double burst) {
        return new PostgresCallLimiter(jdbc, transaction, perSecond, burst);
    }

    private Map<Decision, Integer> callFromTwoServers(double perSecond, double burst, int quota, int calls) throws Exception {
        List<PostgresCallLimiter> servers = List.of(server(perSecond, burst), server(perSecond, burst));
        List<Future<Decision>> answers = new ArrayList<>();
        try (var threads = Executors.newFixedThreadPool(THREADS)) {
            for (int i = 0; i < calls; i++) {
                PostgresCallLimiter one = servers.get(i % 2);
                answers.add(threads.submit(() -> one.tryAcquire(key, quota)));
            }
        }
        Map<Decision, Integer> counts = new EnumMap<>(Decision.class);
        for (Future<Decision> answer : answers) {
            counts.merge(answer.get(), 1, Integer::sum);
        }
        return counts;
    }
}
