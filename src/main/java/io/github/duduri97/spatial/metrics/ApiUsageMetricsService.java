package io.github.duduri97.spatial.metrics;

import jakarta.annotation.PreDestroy;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Lock-free atomic usage accumulator with periodic O(1) batch DB flush and rollback-safe delta restoration.
 */
@Service
public class ApiUsageMetricsService {

    private static final int MAX_PENDING_KEYS = 1_000;

    private record RollupKey(String apiKey, String endpoint, LocalDate date) {}

    private static final Comparator<RollupKey> SAVE_ORDER =
            Comparator.comparing(RollupKey::apiKey).thenComparing(RollupKey::endpoint).thenComparing(RollupKey::date);

    private record DailyKey(String apiKey, LocalDate date) {}

    private record Delta(long requests, long errors, long latencyMs) {
        Delta plus(Delta other) {
            return new Delta(requests + other.requests, errors + other.errors, latencyMs + other.latencyMs);
        }
    }

    private final ApiUsageRollupRepository repository;
    private final TransactionTemplate txTemplate;
    private final Map<RollupKey, Delta> pendingDeltas = new ConcurrentHashMap<>();
    private final Map<DailyKey, AtomicLong> dailyKeyTotals = new ConcurrentHashMap<>();
    private final ReentrantLock flushLock = new ReentrantLock();

    public ApiUsageMetricsService(ApiUsageRollupRepository repository, TransactionTemplate txTemplate) {
        this.repository = repository;
        this.txTemplate = txTemplate;
    }

    /**
     * Atomically checks and reserves 1 unit from today's daily quota using CAS so concurrent bursts cannot overshoot.
     */
    public boolean tryConsumeDailyQuota(String apiKey, int dailyQuota) {
        LocalDate today = LocalDate.now();
        dailyKeyTotals.keySet().removeIf(k -> !k.date().equals(today));
        AtomicLong counter = dailyKeyTotals.computeIfAbsent(new DailyKey(apiKey, today), this::loadInitialDailyCount);
        while (true) {
            long current = counter.get();
            if (current >= dailyQuota) {
                return false;
            }
            if (counter.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    public void record(String apiKey, String rawEndpoint, long latencyMs, boolean isError) {
        recordRollupDelta(apiKey, rawEndpoint, latencyMs, isError, true);
    }

    public void recordAfterQuotaConsumed(String apiKey, String rawEndpoint, long latencyMs, boolean isError) {
        recordRollupDelta(apiKey, rawEndpoint, latencyMs, isError, false);
    }

    private void recordRollupDelta(String apiKey, String rawEndpoint, long latencyMs, boolean isError, boolean incrementDaily) {
        LocalDate today = LocalDate.now();
        if (incrementDaily) {
            dailyKeyTotals.keySet().removeIf(k -> !k.date().equals(today));
            dailyKeyTotals.computeIfAbsent(new DailyKey(apiKey, today), this::loadInitialDailyCount)
                    .incrementAndGet();
        }

        String safeEndpoint = normalizeEndpoint(rawEndpoint);
        RollupKey candidateKey = new RollupKey(apiKey, safeEndpoint, today);
        RollupKey targetKey = (pendingDeltas.containsKey(candidateKey) || pendingDeltas.size() < MAX_PENDING_KEYS)
                ? candidateKey
                : new RollupKey(apiKey, "/openapi/other", today);

        Delta incoming = new Delta(1L, isError ? 1L : 0L, Math.max(0L, latencyMs));
        pendingDeltas.merge(targetKey, incoming, Delta::plus);
    }

    public long getTodayRequestCount(String apiKey) {
        LocalDate today = LocalDate.now();
        return dailyKeyTotals.computeIfAbsent(new DailyKey(apiKey, today), this::loadInitialDailyCount).get();
    }

    @Scheduled(fixedDelay = 2000)
    @PreDestroy
    public void flushPending() {
        if (pendingDeltas.isEmpty()) {
            return;
        }
        flushLock.lock();
        Map<RollupKey, Delta> drained = new HashMap<>();
        try {
            for (RollupKey key : List.copyOf(pendingDeltas.keySet())) {
                Delta d = pendingDeltas.remove(key);
                if (d != null && d.requests() > 0) {
                    drained.put(key, d);
                }
            }
            if (drained.isEmpty()) {
                return;
            }
            try {
                save(drained);
            } catch (DataIntegrityViolationException ex) {
                // Another server inserted the first row of the day at the same moment. Now it is there to add to.
                save(drained);
            }
        } catch (RuntimeException ex) {
            // Restore drained deltas back into memory so zero telemetry counts are lost on transient DB rollback
            drained.forEach((k, d) -> pendingDeltas.merge(k, d, Delta::plus));
            throw ex;
        } finally {
            flushLock.unlock();
        }
    }

    private void save(Map<RollupKey, Delta> drained) {
        txTemplate.executeWithoutResult(status -> {
            // Always in the same order, so two servers never wait for each other's rows.
            for (RollupKey key : drained.keySet().stream().sorted(SAVE_ORDER).toList()) {
                Delta d = drained.get(key);
                if (repository.add(key.apiKey(), key.endpoint(), key.date(), d.requests(), d.errors(), d.latencyMs()) == 0) {
                    ApiUsageRollup rollup = new ApiUsageRollup(key.apiKey(), key.endpoint(), key.date());
                    rollup.addBatch(d.requests(), d.errors(), d.latencyMs());
                    repository.save(rollup);
                }
            }
        });
    }

    public MetricsSummary getSummary() {
        flushPending();
        List<ApiUsageRollup> rollups = repository.findAll();
        long totalRequests = rollups.stream().mapToLong(ApiUsageRollup::getRequestCount).sum();
        long rollupRows = rollups.size();
        double rowReductionPercent = totalRequests == 0
                ? 0.0
                : Math.round(((totalRequests - rollupRows) * 1000.0) / totalRequests) / 10.0;
        return new MetricsSummary(totalRequests, rollupRows, Math.max(0.0, rowReductionPercent), rollups);
    }

    private String normalizeEndpoint(String raw) {
        if (raw == null || raw.isBlank()) {
            return "/openapi/unknown";
        }
        if (raw.startsWith("/openapi/v1/published-layers/")) {
            return "/openapi/v1/published-layers/{layer}/geojson";
        }
        if (raw.startsWith("/openapi/ogc/collections/")) {
            return raw.endsWith("/items")
                    ? "/openapi/ogc/collections/{collectionId}/items"
                    : "/openapi/ogc/collections/{collectionId}";
        }
        return raw.length() <= 115 ? raw : raw.substring(0, 115);
    }

    private AtomicLong loadInitialDailyCount(DailyKey key) {
        return new AtomicLong(repository.sumDailyRequests(key.apiKey(), key.date()));
    }

    public record MetricsSummary(
            long totalRequests,
            long storedRollupRows,
            double rowReductionPercent,
            List<ApiUsageRollup> rollups
    ) {}
}
