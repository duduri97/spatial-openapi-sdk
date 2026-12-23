package io.github.duduri97.spatial.apikey;

import io.github.duduri97.spatial.apikey.CallLimiter.Decision;
import io.github.duduri97.spatial.metrics.ApiUsageMetricsService;
import io.github.duduri97.spatial.metrics.ApiUsageRollupRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class MemoryCallLimiterTest {

    @Autowired
    private ApiUsageRollupRepository repository;
    @Autowired
    private TransactionTemplate transaction;

    /** Why the postgres profile does not use it. */
    @Test
    void twoServersEachAllowTheWholeDailyQuota() {
        String key = "test-" + UUID.randomUUID();
        CallLimiter one = server();
        CallLimiter two = server();
        for (CallLimiter server : new CallLimiter[]{one, two}) {
            for (int i = 0; i < 10; i++) {
                assertThat(server.tryAcquire(key, 10)).isEqualTo(Decision.ALLOWED);
            }
            assertThat(server.tryAcquire(key, 10)).isEqualTo(Decision.DAILY_QUOTA_USED);
        }
    }

    private CallLimiter server() {
        return new MemoryCallLimiter(new TokenBucketRateLimiter(1_000, 1_000), new ApiUsageMetricsService(repository, transaction));
    }
}
