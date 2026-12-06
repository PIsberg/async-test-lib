package com.example;

import java.time.temporal.ChronoUnit;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

import org.junit.jupiter.api.AfterAll;
import org.eclipse.microprofile.faulttolerance.exceptions.TimeoutException;

import io.smallrye.faulttolerance.api.Guard;
import se.deversity.asynctest.AsyncTest;

/**
 * One shared Guard (retry 2, timeout 10 ms); a CPU-bound first attempt ends within a few hundred microseconds of the
 * timeout firing, the retry returns at once. Every call should end with a value; a call that ends with an
 * InterruptedException nobody requested is the defect (see report 143).
 */
class TimeoutRaceTest {
    static final Guard GUARD = Guard.create().withRetry().maxRetries(2).delay(0, ChronoUnit.MILLIS).done()
            .withTimeout().duration(10, ChronoUnit.MILLIS).done().build();
    static final LongAdder ok = new LongAdder(), interrupted = new LongAdder(), timeouts = new LongAdder(), other = new LongAdder(), execs = new LongAdder();

    @AsyncTest(threads = 8, invocations = 1500, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void callRacingTheTimeout() {
        long nanos = 10_000_000L + 1000 * ThreadLocalRandom.current().nextLong(0, 200);
        AtomicInteger attempt = new AtomicInteger();
        try {
            GUARD.call(() -> {
                execs.increment();
                if (attempt.getAndIncrement() == 0) { long end = System.nanoTime() + nanos; while (System.nanoTime() < end) { Thread.onSpinWait(); } }
                return 1;
            }, Integer.class);
            ok.increment();
        } catch (InterruptedException e) { interrupted.increment(); Thread.currentThread().interrupt();
        } catch (TimeoutException e) { timeouts.increment();
        } catch (Throwable e) { other.increment(); }
        Thread.interrupted();
    }

    @AfterAll
    static void report() throws Exception {
        io.smallrye.faulttolerance.standalone.StandaloneFaultTolerance.shutdown();
        System.out.println("RESULT ok=" + ok + " InterruptedException=" + interrupted + " TimeoutException=" + timeouts + " other=" + other + " actionExecutions=" + execs);
    }
}
