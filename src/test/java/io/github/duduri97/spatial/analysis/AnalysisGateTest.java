package io.github.duduri97.spatial.analysis;

import io.github.duduri97.spatial.common.BusyException;
import io.github.duduri97.spatial.common.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnalysisGateTest {

    @Test
    void twoRunTwentyWaitAndTheNextIsRefused() throws Exception {
        AnalysisGate gate = new AnalysisGate(60_000);
        CountDownLatch open = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(2);
        AtomicInteger running = new AtomicInteger(), most = new AtomicInteger();
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Integer>> answers = new ArrayList<>();
            AtomicInteger refused = new AtomicInteger();
            for (int i = 0; i < 30; i++) {
                answers.add(threads.submit(() -> {
                    try {
                        return gate.run(() -> {
                            most.accumulateAndGet(running.incrementAndGet(), Math::max);
                            started.countDown();
                            await(open);
                            return running.getAndDecrement();
                        });
                    } catch (BusyException ex) {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                        return -refused.incrementAndGet();
                    }
                }));
            }
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (refused.get() < 8 && System.nanoTime() < end) {
                Thread.sleep(5);
            }
            open.countDown();
            for (Future<Integer> answer : answers) {
                answer.get(10, TimeUnit.SECONDS);
            }
            assertThat(refused.get()).isEqualTo(8);
            assertThat(most.get()).isEqualTo(2);
        }
        assertThat(gate.<String>run(() -> "free again")).isEqualTo("free again");
    }

    @Test
    void theAnswerSaysWhenToComeBack() {
        var answer = new GlobalExceptionHandler().handleBusy(new BusyException("ANALYSIS_BUSY", HttpStatus.TOO_MANY_REQUESTS, "busy"));
        assertThat(answer.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(answer.getHeaders().getFirst("Retry-After")).isEqualTo("5");
        assertThat(answer.getBody()).containsEntry("code", "ANALYSIS_BUSY").containsEntry("message", "busy");
    }

    @Test
    void whoWaitsTooLongIsToldSoAndAFailureFreesThePlace() throws Exception {
        AnalysisGate gate = new AnalysisGate(50);
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> gate.run(() -> {
                throw new IllegalArgumentException("wrong");
            })).isInstanceOf(IllegalArgumentException.class);
        }
        CountDownLatch open = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(2);
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 2; i++) {
                threads.submit(() -> gate.run(() -> {
                    started.countDown();
                    await(open);
                    return null;
                }));
            }
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> gate.run(() -> null)).isInstanceOfSatisfying(BusyException.class,
                    ex -> assertThat(ex.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
            open.countDown();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
