package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.failsafe.Bulkhead;
import dev.failsafe.CircuitBreaker;
import dev.failsafe.RateLimiter;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants: a bulkhead of 2 never has more than 2 inside and gets every permit back; a bursty
 * rate limiter of 50 per hour grants exactly 50; a count-based breaker window never holds more
 * executions than its capacity and successes + failures == executions.
 */
class FailsafePoliciesProbeTest {
    private Bulkhead<Object> bulkhead;
    private RateLimiter<Object> limiter;
    private CircuitBreaker<Object> breaker;
    private final AtomicInteger inside = new AtomicInteger();
    private final AtomicInteger maxInside = new AtomicInteger();
    private final AtomicInteger granted = new AtomicInteger();

    @BeforeEach
    void setUp() {
        bulkhead = Bulkhead.of(2);
        limiter = RateLimiter.burstyBuilder(50, Duration.ofHours(1)).build();
        breaker = CircuitBreaker.builder().withFailureThreshold(10, 10).withSuccessThreshold(10).build();
    }

    @AfterEach
    void tearDown() {
        assertTrue(maxInside.get() <= 2, "inside the bulkhead at once: " + maxInside.get());
        int permits = 0;
        while (bulkhead.tryAcquirePermit()) {
            permits++;
        }
        assertEquals(2, permits, "bulkhead permits after the run");
        assertEquals(50, granted.get(), "rate limiter permits granted in one period");
        int execs = breaker.getExecutionCount();
        assertTrue(execs <= 10, "breaker window holds " + execs);
        assertEquals(execs, breaker.getSuccessCount() + breaker.getFailureCount(), "successes + failures != executions");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void policiesHoldUnderContention() {
        if (bulkhead.tryAcquirePermit()) {
            try {
                maxInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
                Thread.onSpinWait();
                inside.decrementAndGet();
            } finally {
                bulkhead.releasePermit();
            }
        }
        if (limiter.tryAcquirePermit()) {
            granted.incrementAndGet();
        }
        if (breaker.tryAcquirePermit()) {
            if (ThreadLocalRandom.current().nextInt(4) == 0) {
                breaker.recordFailure();
            } else {
                breaker.recordSuccess();
            }
        }
    }
}
