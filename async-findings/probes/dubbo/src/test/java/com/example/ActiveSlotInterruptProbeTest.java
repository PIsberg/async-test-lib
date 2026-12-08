package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Upstream reproducer: with actives=1 on the consumer, callers queue for the one slot in ActiveLimitFilter.
 * Each caller is interrupted 50 ms into its call, as a request thread is when its client goes away. An
 * interrupted caller must either fail its call or come back with its interrupt flag still set.
 */
class ActiveSlotInterruptProbeTest {
    static final Env env = new Env();
    static Svc svc;
    static final LongAdder calls = new LongAdder();
    static final LongAdder failed = new LongAdder();
    static final LongAdder swallowed = new LongAdder();

    @BeforeAll
    static void start() {
        env.query = "?actives=1";
        svc = env.start();
        for (int i = 0; i < 20; i++) {
            svc.slow("warm-up", 0); // first calls load classes; keep that out of the timed rounds
        }
    }

    @AsyncTest(threads = 4, invocations = 10, timeoutMs = 300_000, useVirtualThreads = false)
    void interruptedWhileQueued() throws InterruptedException {
        Thread me = Thread.currentThread();
        Object callLock = new Object();
        boolean[] inCall = {true};
        Thread interrupter = new Thread(() -> {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                return; // the call finished first
            }
            synchronized (callLock) {
                if (inCall[0]) me.interrupt(); // only while the call is still running
            }
        });
        interrupter.start();
        boolean threw = false;
        long t0 = System.nanoTime();
        try {
            svc.slow("w", 300);
        } catch (RuntimeException e) {
            threw = true;
        }
        synchronized (callLock) {
            inCall[0] = false;
        }
        boolean flag = Thread.interrupted(); // reads and clears it for the next round
        interrupter.interrupt();
        interrupter.join();
        calls.increment();
        if (threw) failed.increment();
        else if (!flag) {
            swallowed.increment();
            System.out.println("SWALLOWED after " + (System.nanoTime() - t0) / 1_000_000 + " ms");
        }
    }

    @AfterAll
    static void verify() {
        env.stop();
        System.out.println("RESULT interrupted calls=" + calls.sum() + " failed=" + failed.sum()
                + " completed with the interrupt flag cleared=" + swallowed.sum());
        assertEquals(0, swallowed.sum(), "calls that ignored the interrupt and cleared the flag");
    }
}
