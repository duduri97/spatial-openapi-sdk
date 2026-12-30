package io.github.duduri97.spatial.analysis;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** At most two analyses run at a time and twenty more wait, so heavy ones cannot take all CPU or all DB connections. */
@Component
public class AnalysisGate {

    static final int MAX_CONCURRENT = 2;
    static final int MAX_WAITING_QUEUE = 20;
    private static final int MAX_WAIT_SECONDS = 10;

    private final Semaphore running = new Semaphore(MAX_CONCURRENT, true);
    private final AtomicInteger inside = new AtomicInteger();

    public <T> T run(Supplier<T> analysis) {
        if (inside.incrementAndGet() > MAX_CONCURRENT + MAX_WAITING_QUEUE) {
            inside.decrementAndGet();
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Spatial analysis queue full (max 20)");
        }
        try {
            if (!running.tryAcquire(MAX_WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Spatial analysis is busy");
            }
            try {
                return analysis.get();
            } finally {
                running.release();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Analysis interrupted");
        } finally {
            inside.decrementAndGet();
        }
    }
}
