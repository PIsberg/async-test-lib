package com.example;

import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.CircuitBreaker;
import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.EventObserverRegistry;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/** Every round: a fresh breaker with a 10 s open window and threads that only fail. No assertion. */
class EarlyTest {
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

    @AsyncTest(threads = 8, invocations = 200, detectAll = true, timeoutMs = 120_000)
    void failUntilOpen() {
        long end = System.nanoTime() + 20_000_000L;
        while (System.nanoTime() < end) {
            var entry = Breakers.enter("backend");
            if (entry != null) Breakers.fail(entry);
        }
    }

    @AfterAll
    static void report() {
        System.out.println("RESULT rounds=" + rounds + " early half opens=" + halfOpens);
    }
}
