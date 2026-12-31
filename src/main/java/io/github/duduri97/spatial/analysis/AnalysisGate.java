package io.github.duduri97.spatial.analysis;

import io.github.duduri97.spatial.common.WorkGate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** At most two analyses run at a time and twenty more wait. */
@Component
public class AnalysisGate extends WorkGate {

    static final int MAX_CONCURRENT = 2;
    static final int MAX_WAITING_QUEUE = 20;
    private static final long MAX_WAIT_MILLIS = 10_000;

    @Autowired
    public AnalysisGate() {
        this(MAX_WAIT_MILLIS);
    }

    AnalysisGate(long maxWaitMillis) {
        super("ANALYSIS_BUSY", MAX_CONCURRENT, MAX_WAITING_QUEUE, maxWaitMillis);
    }
}
