package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.netflix.hystrix.HystrixCommand;
import com.netflix.hystrix.HystrixCommandGroupKey;
import com.netflix.hystrix.HystrixCommandKey;
import com.netflix.hystrix.HystrixCommandProperties;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants for Hystrix semaphore isolation (max 2 concurrent, circuit breaker off): run() is never entered by
 * more than 2 callers at once; every execute() returns either its own value or the fallback, never another
 * caller's; successes + fallbacks == calls.
 */
class HystrixSemaphoreProbeTest {
    static final AtomicInteger INSIDE = new AtomicInteger();
    static final AtomicInteger MAX_INSIDE = new AtomicInteger();
    private static final AtomicInteger KEY = new AtomicInteger();

    static final class Cmd extends HystrixCommand<Integer> {
        private final int value;
        Cmd(String key, int value) {
            super(Setter.withGroupKey(HystrixCommandGroupKey.Factory.asKey("probe"))
                    .andCommandKey(HystrixCommandKey.Factory.asKey(key))
                    .andCommandPropertiesDefaults(HystrixCommandProperties.Setter()
                            .withExecutionIsolationStrategy(HystrixCommandProperties.ExecutionIsolationStrategy.SEMAPHORE)
                            .withExecutionIsolationSemaphoreMaxConcurrentRequests(2)
                            .withFallbackIsolationSemaphoreMaxConcurrentRequests(100)
                            .withCircuitBreakerEnabled(false)
                            .withExecutionTimeoutEnabled(false)
                            .withRequestCacheEnabled(false)
                            .withRequestLogEnabled(false)));
            this.value = value;
        }
        @Override protected Integer run() {
            MAX_INSIDE.accumulateAndGet(INSIDE.incrementAndGet(), Math::max);
            Thread.onSpinWait();
            INSIDE.decrementAndGet();
            return value;
        }
        @Override protected Integer getFallback() { return -1; }
    }

    private String key;
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger successes = new AtomicInteger();
    private final AtomicInteger fallbacks = new AtomicInteger();
    private final AtomicInteger wrong = new AtomicInteger();

    @BeforeEach
    void setUp() {
        INSIDE.set(0);
        MAX_INSIDE.set(0);
        key = "probe" + KEY.incrementAndGet();
    }

    @AfterEach
    void tearDown() {
        assertTrue(MAX_INSIDE.get() <= 2, "callers inside run() at once with semaphore 2: " + MAX_INSIDE.get());
        assertEquals(0, wrong.get(), "execute() returned another caller's value");
        assertEquals(calls.get(), successes.get() + fallbacks.get(), "successes + fallbacks vs calls");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void execute() {
        int v = calls.incrementAndGet();
        Integer r = new Cmd(key, v).execute();
        if (r == -1) fallbacks.incrementAndGet();
        else if (r == v) successes.incrementAndGet();
        else wrong.incrementAndGet();
    }
}
