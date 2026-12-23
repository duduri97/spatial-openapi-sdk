package io.github.duduri97.spatial.apikey;

/** Counts the calls of one API key against its per-second and daily limits. */
public interface CallLimiter {

    enum Decision { ALLOWED, TOO_FAST, DAILY_QUOTA_USED }

    Decision tryAcquire(String trackingKey, int dailyQuota);
}
