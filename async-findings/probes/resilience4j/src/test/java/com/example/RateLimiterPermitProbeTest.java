package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariant: within one (hour-long) refresh period, exactly limitForPeriod permits are granted. */
class RateLimiterPermitProbeTest {
    private RateLimiter limiter;
    private final AtomicInteger granted = new AtomicInteger();

    @BeforeEach
    void setUp() {
        limiter = RateLimiter.of("probe", RateLimiterConfig.custom()
                .limitForPeriod(50).limitRefreshPeriod(Duration.ofHours(1)).timeoutDuration(Duration.ZERO).build());
    }

    @AfterEach
    void tearDown() {
        assertEquals(50, granted.get(), "permits granted in one period");
        assertEquals(0, limiter.getMetrics().getAvailablePermissions(), "available permissions after exhaustion");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void grantsExactlyTheLimit() {
        if (limiter.acquirePermission()) {
            granted.incrementAndGet();
        }
    }
}
