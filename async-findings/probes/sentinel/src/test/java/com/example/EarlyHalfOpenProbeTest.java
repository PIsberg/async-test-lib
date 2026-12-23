package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.CircuitBreaker;
import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.EventObserverRegistry;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Each round loads a fresh exception-count breaker with a 10 s open window; 8 threads call through it and fail every
 * call for 20 ms. The breaker opens in that time, and it must stay OPEN for 10 s, so no round may see a move to
 * HALF_OPEN. Fails on 1.8.10.
 */
class EarlyHalfOpenProbeTest {
    static final AtomicInteger rounds = new AtomicInteger();
    static final LongAdder halfOpens = new LongAdder();

    static {
        EventObserverRegistry.getInstance().addStateChangeObserver("count", (from, to, rule, value) -> {
            if (to == CircuitBreaker.State.HALF_OPEN) halfOpens.increment();
        });
    }

    @BeforeEachInvocation
    void freshBreaker() {
        Breakers.rule("backend", 1 + rounds.incrementAndGet() % 2, 10);
    }

    @AsyncTest(threads = 8, invocations = 200, timeoutMs = 120_000)
    void failUntilOpen() {
        long end = System.nanoTime() + 20_000_000L;
        while (System.nanoTime() < end) {
            var entry = Breakers.enter("backend");
            if (entry != null) Breakers.fail(entry);
        }
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT rounds=" + rounds + " moves to HALF_OPEN inside the 10 s window=" + halfOpens);
        assertEquals(0, halfOpens.sum(), "breakers that went half open before their 10 s open window had passed");
    }
}
