package com.example;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Consumer actives=1: a worker waiting for the only slot is interrupted after 50 ms. A caller that honours the
 * interrupt leaves slow() with an exception and its flag set; ActiveLimitFilter swallows it and keeps waiting.
 */
class InterruptTest {
    static Env env = new Env(); static Svc svc;
    static final AtomicInteger honoured = new AtomicInteger(), swallowed = new AtomicInteger();
    static final AtomicLong waitedMs = new AtomicLong();

    @BeforeAll static void start() { env.query = "?actives=1"; svc = env.start(); }

    @AsyncTest(threads = 4, invocations = 5, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
    void interrupted() {
        Thread me = Thread.currentThread();
        Thread killer = new Thread(() -> { try { Thread.sleep(50); } catch (InterruptedException e) { return; } me.interrupt(); });
        killer.start();
        long t0 = System.nanoTime();
        try { svc.slow("w", 100); swallowed.incrementAndGet(); } catch (RuntimeException e) { honoured.incrementAndGet(); }
        waitedMs.addAndGet((System.nanoTime() - t0) / 1_000_000);
        killer.interrupt();
        Thread.interrupted();
    }

    @AfterAll static void report() { env.stop(); System.out.println("RESULT honoured=" + honoured + " swallowed=" + swallowed + " totalWaitMs=" + waitedMs); }
}
