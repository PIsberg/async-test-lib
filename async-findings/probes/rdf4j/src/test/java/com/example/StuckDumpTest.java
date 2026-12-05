package com.example;

import java.util.concurrent.locks.LockSupport;
import se.deversity.asynctest.AsyncTest;

/**
 * About async-test-lib itself, no RDF4J: every worker is stuck in {@link #parkHere}. Does the timeout report
 * show where? Expected to fail with a timeout; run with -Dtest=StuckDumpTest -Dprobe.stuck=true.
 */
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "probe.stuck", matches = "true")
class StuckDumpTest {
    static void parkHere() {
        long end = System.nanoTime() + 30_000_000_000L;
        while (System.nanoTime() < end) {
            LockSupport.parkNanos(1_000_000_000L);
        }
    }

    static final java.util.concurrent.Semaphore PERMITS = new java.util.concurrent.Semaphore(2);

    /** Acquires and releases in try/finally; the run times out while both permits are held. */
    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 3_000, detectAll = true, useVirtualThreads = false)
    void permitsHeldAtTimeout() throws InterruptedException {
        PERMITS.acquire();
        try {
            parkHere();
        } finally {
            PERMITS.release();
        }
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 3_000)
    void virtualWorkers() {
        parkHere();
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 3_000, useVirtualThreads = false)
    void platformWorkers() {
        parkHere();
    }
}
