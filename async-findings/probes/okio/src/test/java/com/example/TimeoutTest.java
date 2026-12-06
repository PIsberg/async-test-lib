package com.example;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import okio.AsyncTimeout;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers each time a 0 or 80 ms step against a 30 ms AsyncTimeout; exit() must say timed out iff the step was long. */
class TimeoutTest {
    static final AtomicLong right = new AtomicLong(), wrong = new AtomicLong(), n = new AtomicLong();
    static final ThreadLocal<AsyncTimeout> at = ThreadLocal.withInitial(() -> { var t = new AsyncTimeout() { protected void timedOut() { } }; t.timeout(30, TimeUnit.MILLISECONDS); return t; });

    @AsyncTest(threads = 8, invocations = 300, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void step() throws Exception {
        boolean slow = n.incrementAndGet() % 4 == 0;
        var t = at.get(); t.enter();
        if (slow) Thread.sleep(80);
        if (t.exit() == slow) right.incrementAndGet(); else wrong.incrementAndGet();
    }

    @AfterAll
    static void report() { System.out.println("RESULT right=" + right + " wrong=" + wrong); }
}
