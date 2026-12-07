package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.netty.util.HashedWheelTimer;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Upstream reproducer: a thread whose interrupt flag is set keeps it across newTimeout(). Each round starts a
 * fresh HashedWheelTimer and its first callers arrive together, as they do when a server's first requests
 * schedule their timeouts; newTimeout() starts the worker and waits for it in start().
 */
class NewTimeoutInterruptProbeTest {
    static volatile HashedWheelTimer timer;
    static final LongAdder calls = new LongAdder();
    static final LongAdder lost = new LongAdder();

    @BeforeEachInvocation
    void freshTimer() {
        timer = new HashedWheelTimer(1, TimeUnit.MILLISECONDS);
    }

    @AsyncTest(threads = 8, invocations = 50, timeoutMs = 120_000, useVirtualThreads = false)
    void scheduleWhileInterrupted() {
        Thread.currentThread().interrupt();
        timer.newTimeout(t -> { }, 10, TimeUnit.MILLISECONDS);
        calls.increment();
        if (!Thread.interrupted()) { // reads and clears the flag, so the worker thread is clean for the next round
            lost.increment();
        }
    }

    @AfterEachInvocation
    void stopTimer() {
        timer.stop();
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT newTimeout calls by an interrupted thread=" + calls.sum() + " came back with the flag cleared=" + lost.sum());
        assertEquals(0, lost.sum(), "newTimeout() calls that cleared the caller's interrupt flag");
    }
}
