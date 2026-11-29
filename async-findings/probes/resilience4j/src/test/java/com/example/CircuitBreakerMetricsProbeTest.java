package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariant: buffered calls never exceed the window and successful + failed == buffered. */
class CircuitBreakerMetricsProbeTest {
    private CircuitBreaker breaker;

    @BeforeEach
    void setUp() {
        breaker = CircuitBreaker.of("probe", CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(10).minimumNumberOfCalls(10).failureRateThreshold(100f).build());
    }

    @AfterEach
    void tearDown() {
        CircuitBreaker.Metrics m = breaker.getMetrics();
        assertTrue(m.getNumberOfBufferedCalls() <= 10, "buffered " + m.getNumberOfBufferedCalls());
        assertEquals(m.getNumberOfBufferedCalls(), m.getNumberOfSuccessfulCalls() + m.getNumberOfFailedCalls(),
                "successful + failed != buffered");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void windowStaysConsistent() {
        if (breaker.tryAcquirePermission()) {
            if (ThreadLocalRandom.current().nextInt(4) == 0) {
                breaker.onError(1, TimeUnit.MILLISECONDS, new IllegalStateException("probe"));
            } else {
                breaker.onSuccess(1, TimeUnit.MILLISECONDS);
            }
        }
    }
}
