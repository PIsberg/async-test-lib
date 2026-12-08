package com.example;

import java.time.temporal.ChronoUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.AfterAll;
import org.eclipse.microprofile.faulttolerance.exceptions.CircuitBreakerOpenException;

import io.smallrye.faulttolerance.api.CircuitBreakerState;
import io.smallrye.faulttolerance.api.Guard;
import se.deversity.asynctest.AsyncTest;

/**
 * One shared Guard with a circuit breaker (delay 0, so open turns half-open at once) and an onStateChange observer.
 * The breaker only moves CLOSED to OPEN to HALF_OPEN to CLOSED or OPEN; an observer that is told OPEN twice, or
 * HALF_OPEN twice, was notified out of order (see report 143).
 */
class CircuitBreakerObserverTest {
    static final AtomicReference<CircuitBreakerState> LAST = new AtomicReference<>(CircuitBreakerState.CLOSED);
    static final LongAdder transitions = new LongAdder(), illegal = new LongAdder();
    static final AtomicInteger calls = new AtomicInteger();
    static final Guard GUARD = Guard.create().withCircuitBreaker().requestVolumeThreshold(2).failureRatio(1.0).delay(0, ChronoUnit.MILLIS).successThreshold(1)
            .onStateChange(s -> {
                CircuitBreakerState prev = LAST.getAndSet(s);
                transitions.increment();
                boolean legal = switch (prev) { case CLOSED -> s == CircuitBreakerState.OPEN; case OPEN -> s == CircuitBreakerState.HALF_OPEN; case HALF_OPEN -> s != CircuitBreakerState.HALF_OPEN; };
                if (!legal) illegal.increment();
            }).done().build();

    @AsyncTest(threads = 8, invocations = 400, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void callsThroughTheBreaker() {
        for (int i = 0; i < 20; i++) {
            try {
                GUARD.call(() -> { if (calls.incrementAndGet() % 5 != 0) throw new IllegalStateException(); return 1; }, Integer.class);
            } catch (IllegalStateException | CircuitBreakerOpenException e) {
                // expected
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }
    }

    @AfterAll
    static void report() throws Exception {
        io.smallrye.faulttolerance.standalone.StandaloneFaultTolerance.shutdown();
        System.out.println("RESULT notifications=" + transitions + " outOfOrder=" + illegal);
        assertEquals(0, illegal.sum(), "state change notifications the breaker's own state machine cannot produce");
    }
}
