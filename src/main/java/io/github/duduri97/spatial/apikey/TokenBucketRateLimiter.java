package io.github.duduri97.spatial.apikey;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bounded per-key Token Bucket rate limiter protecting OpenAPI endpoints against short-window bursts.
 */
@Component
public class TokenBucketRateLimiter {

    private static final int MAX_BUCKETS = 2_000;
    private final double permitsPerSecond;
    private final double burstCapacity;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    private static final class Bucket {
        double tokens;
        long lastRefillNanos;

        Bucket(double initialTokens, long nowNanos) {
            this.tokens = initialTokens;
            this.lastRefillNanos = nowNanos;
        }
    }

    public TokenBucketRateLimiter(
            @Value("${spatial.ratelimit.permits-per-second:50.0}") double permitsPerSecond,
            @Value("${spatial.ratelimit.burst-capacity:100.0}") double burstCapacity) {
        this.permitsPerSecond = Math.max(1.0, permitsPerSecond);
        this.burstCapacity = Math.max(1.0, burstCapacity);
    }

    public boolean tryAcquire(String keyIdentifier) {
        String bucketKey = (buckets.containsKey(keyIdentifier) || buckets.size() < MAX_BUCKETS)
                ? keyIdentifier : "__shared_overflow__";

        Bucket bucket = buckets.computeIfAbsent(bucketKey, k -> new Bucket(burstCapacity, System.nanoTime()));
        synchronized (bucket) {
            long now = System.nanoTime();
            double elapsedSec = Math.max(0.0, (now - bucket.lastRefillNanos) / 1_000_000_000.0);
            if (elapsedSec > 0.0) {
                bucket.tokens = Math.min(burstCapacity, bucket.tokens + elapsedSec * permitsPerSecond);
                bucket.lastRefillNanos = now;
            }
            if (bucket.tokens >= 1.0) {
                bucket.tokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
