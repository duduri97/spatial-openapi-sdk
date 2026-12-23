package io.github.duduri97.spatial.metrics;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/** Two services on one database stand for two servers. */
@SpringBootTest
class TwoServersUsageTest {

    private static final int ROUNDS = 200;

    @Autowired
    private ApiUsageRollupRepository repository;
    @Autowired
    private TransactionTemplate txTemplate;

    @Test
    void losesNoCountWhenBothServersSaveAtTheSameTime() throws Exception {
        String key = "two-" + UUID.randomUUID().toString().substring(0, 8);
        CyclicBarrier together = new CyclicBarrier(2);
        List<Future<?>> servers = new ArrayList<>();
        try (var threads = Executors.newFixedThreadPool(2)) {
            for (int s = 0; s < 2; s++) {
                ApiUsageMetricsService server = new ApiUsageMetricsService(repository, txTemplate);
                servers.add(threads.submit(() -> {
                    for (int i = 0; i < ROUNDS; i++) {
                        server.recordAfterQuotaConsumed(key, "/openapi/v1/transform", 1, false);
                        together.await();
                        saveOrKeepForLater(server);
                    }
                    server.flushPending();
                    return null;
                }));
            }
            for (Future<?> server : servers) {
                server.get();
            }
        }
        assertThat(repository.sumDailyRequests(key, LocalDate.now())).isEqualTo(2L * ROUNDS);
    }

    /** Both may insert the first row of the day at once. The one refused keeps its counts for the next save. */
    private static void saveOrKeepForLater(ApiUsageMetricsService server) {
        try {
            server.flushPending();
        } catch (DataAccessException ex) {
            // Kept in memory; the scheduler would try again two seconds later.
        }
    }
}
