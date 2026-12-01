package io.github.duduri97.spatial.apikey;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TokenBucketRateLimiterTest {

    @Test
    void enforcesBurstCapacityAndRejectsExcessCallsImmediately() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1.0, 3.0);
        assertThat(limiter.tryAcquire("client-a")).isTrue();
        assertThat(limiter.tryAcquire("client-a")).isTrue();
        assertThat(limiter.tryAcquire("client-a")).isTrue();
        assertThat(limiter.tryAcquire("client-a")).isFalse();

        // Independent key has its own isolated bucket
        assertThat(limiter.tryAcquire("client-b")).isTrue();
    }
}
