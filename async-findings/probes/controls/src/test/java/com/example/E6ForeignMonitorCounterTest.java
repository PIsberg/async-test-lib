package com.example;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

class E6ForeignMonitorCounterTest {
    static final long MAX = 3;
    private final Object makeLock = new Object();
    private final AtomicLong createCount = new AtomicLong();
    private int makeCount;

    @BeforeEach void setUp() { createCount.set(0); makeCount = 0; }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void reserveOrRelease() {
        synchronized (makeLock) {
            final long n = createCount.incrementAndGet();
            if (n > MAX) {
                createCount.decrementAndGet();
            } else {
                makeCount++;
            }
        }
        synchronized (makeLock) {
            if (makeCount > 0) { makeCount--; createCount.decrementAndGet(); }
        }
    }
}
