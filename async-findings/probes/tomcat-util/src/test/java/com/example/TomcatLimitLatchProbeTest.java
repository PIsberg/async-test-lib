package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import org.apache.tomcat.util.threads.LimitLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariant: Tomcat's connection LimitLatch(2) never admits more than 2 holders, and its count returns to 0. */
class TomcatLimitLatchProbeTest {
    private LimitLatch latch;
    private final AtomicInteger inside = new AtomicInteger();
    private final AtomicInteger maxInside = new AtomicInteger();

    @BeforeEach
    void setUp() {
        latch = new LimitLatch(2);
    }

    @AfterEach
    void tearDown() {
        assertTrue(maxInside.get() <= 2, "holders at once with limit 2: " + maxInside.get());
        assertEquals(0, latch.getCount(), "latch count at the end");
        assertEquals(false, latch.hasQueuedThreads(), "threads still queued");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void acquireRelease() throws InterruptedException {
        latch.countUpOrAwait();
        try {
            maxInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
            Thread.onSpinWait();
            inside.decrementAndGet();
        } finally {
            latch.countDown();
        }
    }
}
