package io.github.duduri97.spatial.metrics;

import java.util.Locale;

/** Where the time of one request went: waiting for a DB connection, holding one, and everything together. */
final class RequestTiming {

    private static final ThreadLocal<RequestTiming> CURRENT = new ThreadLocal<>();

    private final long startedAt = System.nanoTime();
    private long waitedNanos;
    private long heldNanos;

    static void begin() {
        CURRENT.set(new RequestTiming());
    }

    /** Null outside a request, for example in a scheduled job. */
    static RequestTiming current() {
        return CURRENT.get();
    }

    static void end() {
        CURRENT.remove();
    }

    void waited(long nanos) {
        waitedNanos += nanos;
    }

    void held(long nanos) {
        heldNanos += nanos;
    }

    /** Value of the standard Server-Timing header; browsers show it in their network panel. */
    String headerValue() {
        return String.format(Locale.ROOT, "db-wait;dur=%.2f, db-hold;dur=%.2f, app;dur=%.2f",
                waitedNanos / 1e6, heldNanos / 1e6, (System.nanoTime() - startedAt) / 1e6);
    }
}
