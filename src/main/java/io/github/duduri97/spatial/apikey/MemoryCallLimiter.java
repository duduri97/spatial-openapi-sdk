package io.github.duduri97.spatial.apikey;

import io.github.duduri97.spatial.metrics.ApiUsageMetricsService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Counts in this server's memory. Right for one server: with two, each allows the full limit. */
@Component
@ConditionalOnProperty(name = "spatial.ratelimit.store", havingValue = "memory", matchIfMissing = true)
public class MemoryCallLimiter implements CallLimiter {

    private final TokenBucketRateLimiter perSecond;
    private final ApiUsageMetricsService usage;

    public MemoryCallLimiter(TokenBucketRateLimiter perSecond, ApiUsageMetricsService usage) {
        this.perSecond = perSecond;
        this.usage = usage;
    }

    @Override
    public Decision tryAcquire(String trackingKey, int dailyQuota) {
        if (!perSecond.tryAcquire(trackingKey)) {
            return Decision.TOO_FAST;
        }
        return usage.tryConsumeDailyQuota(trackingKey, dailyQuota) ? Decision.ALLOWED : Decision.DAILY_QUOTA_USED;
    }
}
