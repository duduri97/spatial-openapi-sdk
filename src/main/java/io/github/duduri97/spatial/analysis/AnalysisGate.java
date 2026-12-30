package io.github.duduri97.spatial.analysis;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** At most two analyses run at a time and twenty more wait, so heavy ones cannot take all CPU or all DB connections. */
@Component
public class AnalysisGate {

    static final int MAX_CONCURRENT = 2;
    static final int MAX_WAITING_QUEUE = 20;
    private static final long MAX_WAIT_MILLIS = 10_000;

    private final Semaphore running = new Semaphore(MAX_CONCURRENT, true);
    private final AtomicInteger inside = new AtomicInteger();
    private final long maxWaitMillis;

    @Autowired
    public AnalysisGate() {
        this(MAX_WAIT_MILLIS);
    }

    AnalysisGate(long maxWaitMillis) {
        this.maxWaitMillis = maxWaitMillis;
    }

    public <T> T run(Supplier<T> analysis) {
        if (inside.incrementAndGet() > MAX_CONCURRENT + MAX_WAITING_QUEUE) {
            inside.decrementAndGet();
            throw new AnalysisBusyException(HttpStatus.TOO_MANY_REQUESTS, "Too many analyses are waiting already. Try again shortly.");
        }
        try {
            if (!running.tryAcquire(maxWaitMillis, TimeUnit.MILLISECONDS)) {
                throw new AnalysisBusyException(HttpStatus.SERVICE_UNAVAILABLE, "Other analyses took too long. Try again shortly.");
            }
            try {
                return analysis.get();
            } finally {
                running.release();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AnalysisBusyException(HttpStatus.SERVICE_UNAVAILABLE, "Analysis interrupted");
        } finally {
            inside.decrementAndGet();
        }
    }
}
