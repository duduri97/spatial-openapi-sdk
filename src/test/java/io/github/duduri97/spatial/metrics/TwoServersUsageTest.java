package io.github.duduri97.spatial.metrics;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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
        assertThat(saveFromTwoServers(ROUNDS)).isEqualTo(2L * ROUNDS);
    }

    @Test
    void bothMayMakeTheFirstRowOfTheDay() throws Exception {
        for (int i = 0; i < 30; i++) {
            assertThat(saveFromTwoServers(1)).isEqualTo(2);
        }
    }

    /** Each server saves one call per round, both at the same moment. Answers the saved number of calls. */
    private long saveFromTwoServers(int rounds) throws Exception {
        String key = "two-" + UUID.randomUUID().toString().substring(0, 8);
        CyclicBarrier together = new CyclicBarrier(2);
        List<Future<?>> servers = new ArrayList<>();
        try (var threads = Executors.newFixedThreadPool(2)) {
            for (int s = 0; s < 2; s++) {
                ApiUsageMetricsService server = new ApiUsageMetricsService(repository, txTemplate);
                servers.add(threads.submit(() -> {
                    for (int i = 0; i < rounds; i++) {
                        server.recordAfterQuotaConsumed(key, "/openapi/v1/transform", 1, false);
                        together.await();
                        server.flushPending();
                    }
                    return null;
                }));
            }
            for (Future<?> server : servers) {
                server.get();
            }
        }
        return repository.sumDailyRequests(key, LocalDate.now());
    }
}
