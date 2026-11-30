package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariant: never more than maxConcurrentCalls inside; every permit comes back. */
class BulkheadPermitProbeTest {
    private Bulkhead bulkhead;
    private final AtomicInteger inside = new AtomicInteger();
    private final AtomicInteger maxInside = new AtomicInteger();

    @BeforeEach
    void setUp() {
        bulkhead = Bulkhead.of("probe", BulkheadConfig.custom()
                .maxConcurrentCalls(2).maxWaitDuration(Duration.ZERO).build());
    }

    @AfterEach
    void tearDown() {
        assertTrue(maxInside.get() <= 2, "inside the bulkhead at once: " + maxInside.get());
        assertEquals(2, bulkhead.getMetrics().getAvailableConcurrentCalls(), "a permit was lost or duplicated");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void permitsStayBounded() {
        if (bulkhead.tryAcquirePermission()) {
            try {
                int now = inside.incrementAndGet();
                maxInside.accumulateAndGet(now, Math::max);
                Thread.onSpinWait();
                inside.decrementAndGet();
            } finally {
                bulkhead.onComplete();
            }
        }
    }
}
