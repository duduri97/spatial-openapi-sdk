package io.github.duduri97.spatial.apikey;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.Optional;

/**
 * Counts in one PostgreSQL row per key, so every server sees the same number. An allowed call is one UPDATE: the row
 * lock puts simultaneous calls of one key in order, and the WHERE is checked again after waiting for the lock.
 */
@Component
@ConditionalOnProperty(name = "spatial.ratelimit.store", havingValue = "postgres")
public class PostgresCallLimiter implements CallLimiter {

    /** Any fixed number: servers starting together create the table one after the other. */
    private static final long CREATE_LOCK = 7_205_2026L;

    /**
     * UNLOGGED: no disk write to wait for on each call. If the database crashes the table is emptied, and the day's
     * count starts again from the saved usage.
     */
    private static final String CREATE = """
            CREATE UNLOGGED TABLE IF NOT EXISTS api_call_limits (
                api_key     varchar(64)      PRIMARY KEY,
                tokens      double precision NOT NULL,
                refilled_at timestamptz      NOT NULL,
                usage_date  date             NOT NULL,
                used        bigint           NOT NULL
            )
            """;

    private static final String TOKENS_NOW =
            "LEAST(:burst, tokens + GREATEST(0, EXTRACT(EPOCH FROM clock_timestamp() - refilled_at)) * :perSecond)";

    /** A server whose clock is still before midnight counts on the newer day. */
    private static final String TAKE = """
            UPDATE api_call_limits
            SET tokens = %1$s - 1,
                refilled_at = GREATEST(refilled_at, clock_timestamp()),
                used = CASE WHEN usage_date < :today THEN 1 ELSE used + 1 END,
                usage_date = GREATEST(usage_date, :today)
            WHERE api_key = :key AND %1$s >= 1 AND (usage_date < :today OR used < :quota)
            """.formatted(TOKENS_NOW);

    private static final String FIRST_CALL = """
            INSERT INTO api_call_limits (api_key, tokens, refilled_at, usage_date, used)
            SELECT :key, :burst, clock_timestamp(), :today, COALESCE(SUM(request_count), 0)
            FROM api_usage_rollups WHERE api_key = :key AND usage_date = :today
            ON CONFLICT (api_key) DO NOTHING
            """;

    private static final String DAY_IS_USED_UP =
            "SELECT usage_date >= :today AND used >= :quota FROM api_call_limits WHERE api_key = :key";

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final double perSecond;
    private final double burst;

    public PostgresCallLimiter(
            JdbcClient jdbc,
            TransactionTemplate transaction,
            @Value("${spatial.ratelimit.permits-per-second:50.0}") double perSecond,
            @Value("${spatial.ratelimit.burst-capacity:100.0}") double burst) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.perSecond = Math.max(1.0, perSecond);
        this.burst = Math.max(1.0, burst);
    }

    @PostConstruct
    void createTable() {
        transaction.executeWithoutResult(status -> {
            jdbc.sql("SELECT pg_advisory_xact_lock(:lock)").param("lock", CREATE_LOCK).query().listOfRows();
            jdbc.sql(CREATE).update();
        });
    }

    @Override
    public Decision tryAcquire(String trackingKey, int dailyQuota) {
        LocalDate today = LocalDate.now();
        if (take(trackingKey, dailyQuota, today)) {
            return Decision.ALLOWED;
        }
        Optional<Boolean> dayUsedUp = jdbc.sql(DAY_IS_USED_UP)
                .param("key", trackingKey).param("today", today).param("quota", dailyQuota)
                .query(Boolean.class).optional();
        if (dayUsedUp.isEmpty()) {
            // The first call of this key. Another server may insert the row first; then this one counts on it.
            jdbc.sql(FIRST_CALL).param("key", trackingKey).param("burst", burst).param("today", today).update();
            if (take(trackingKey, dailyQuota, today)) {
                return Decision.ALLOWED;
            }
        }
        return dayUsedUp.orElse(false) ? Decision.DAILY_QUOTA_USED : Decision.TOO_FAST;
    }

    private boolean take(String trackingKey, int dailyQuota, LocalDate today) {
        return jdbc.sql(TAKE)
                .param("key", trackingKey).param("today", today).param("quota", dailyQuota)
                .param("burst", burst).param("perSecond", perSecond)
                .update() == 1;
    }
}
