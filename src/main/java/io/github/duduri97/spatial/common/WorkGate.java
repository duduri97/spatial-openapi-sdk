package io.github.duduri97.spatial.common;

import org.springframework.http.HttpStatus;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Lets a few jobs run at a time and some more wait, so heavy ones cannot take all CPU and memory.
 * Pictures (4), old tiles (4) and shape analysis (2) together are as many as the DB connections of the default pool (10).
 */
public class WorkGate {

    private final String busyCode;
    private final int maxInside;
    private final long maxWaitMillis;
    private final Semaphore running;
    private final AtomicInteger inside = new AtomicInteger();

    /** @param busyCode the `code` in the answer to requests that are turned away */
    public WorkGate(String busyCode, int maxRunning, int maxWaiting, long maxWaitMillis) {
        this.busyCode = busyCode;
        this.maxInside = maxRunning + maxWaiting;
        this.maxWaitMillis = maxWaitMillis;
        this.running = new Semaphore(maxRunning, true);
    }

    public <T> T run(Supplier<T> work) {
        if (inside.incrementAndGet() > maxInside) {
            inside.decrementAndGet();
            throw new BusyException(busyCode, HttpStatus.TOO_MANY_REQUESTS, "Too many requests are waiting already. Try again shortly.");
        }
        try {
            if (!running.tryAcquire(maxWaitMillis, TimeUnit.MILLISECONDS)) {
                throw new BusyException(busyCode, HttpStatus.SERVICE_UNAVAILABLE, "Other requests took too long. Try again shortly.");
            }
            try {
                return work.get();
            } finally {
                running.release();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusyException(busyCode, HttpStatus.SERVICE_UNAVAILABLE, "Interrupted while waiting");
        } finally {
            inside.decrementAndGet();
        }
    }
}
