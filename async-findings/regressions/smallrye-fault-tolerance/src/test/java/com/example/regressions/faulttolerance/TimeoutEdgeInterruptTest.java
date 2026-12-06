package com.example.regressions.faulttolerance;

import io.smallrye.faulttolerance.api.Guard;
import org.eclipse.microprofile.faulttolerance.exceptions.TimeoutException;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestRunner;

import java.time.temporal.ChronoUnit;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

import static com.example.regressions.faulttolerance.Runs.causeChain;
import static com.example.regressions.faulttolerance.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SmallRye Fault Tolerance 7.1.1, standalone {@code Guard}: a call whose action returns right at its
 * timeout is interrupted after it finished, so it ends with an {@code InterruptedException} nobody
 * asked for, or returns with the interrupt flag set (async-findings report 143, defect 1, #2018).
 * {@code TimeoutExecution.timeoutAndInterrupt} wins its compare-and-set, then interrupts the caller
 * thread; when the action returns between the two, the caller's {@code Thread.interrupted()} check
 * finds no flag, and the late interrupt lands in {@code FutureImpl.awaitBlocking}, which throws a new
 * {@code InterruptedException}. The report saw 12 to 21 of 12,000 calls with {@code Retry(2)}.
 *
 * <p>One shared guard, retry 2 and a 10 ms timeout, as in the report. Eight workers each make 50
 * calls a round; a first attempt spins for the timeout plus 0 to 200 microseconds, the window the
 * report used, and a retry returns at once. Every call must end with its value or the documented
 * {@code TimeoutException}, and never with the caller interrupted. This allows 60 rounds (24,000
 * calls), and the runner stops at the first failing round. The twin is the same workload with a
 * 1,000 ms timeout, a margin no attempt reaches, and every call must return its value.
 */
class TimeoutEdgeInterruptTest {

    private static final int THREADS = 8;
    private static final int CALLS = 50;
    private static final long SPIN_MS = 10;

    private static long run(long timeoutMs, int rounds) throws Throwable {
        Guard guard = Guard.create()
                .withRetry().maxRetries(2).delay(0, ChronoUnit.MILLIS).done()
                .withTimeout().duration(timeoutMs, ChronoUnit.MILLIS).done()
                .build();
        AtomicInteger bodies = new AtomicInteger();
        LongAdder values = new LongAdder();
        AsyncTestRunner.run(config(THREADS, rounds).build(), () -> {
            int round = bodies.getAndIncrement() / THREADS;
            for (int i = 0; i < CALLS; i++) {
                long spinNanos = SPIN_MS * 1_000_000L + 1_000L * ThreadLocalRandom.current().nextLong(0, 200);
                AtomicInteger attempts = new AtomicInteger();
                String ended;
                try {
                    guard.call(() -> {
                        if (attempts.getAndIncrement() == 0) {
                            long end = System.nanoTime() + spinNanos;
                            while (System.nanoTime() < end) {
                                Thread.onSpinWait();
                            }
                        }
                        return 1;
                    }, Integer.class);
                    values.increment();
                    ended = "returned its value";
                } catch (InterruptedException e) {
                    Thread.interrupted();
                    throw new AssertionError("a late timeout interrupt reached a call that finished at its " + timeoutMs
                            + " ms timeout: it threw InterruptedException after " + attempts.get() + " attempts in round "
                            + round, e);
                } catch (TimeoutException documented) {
                    ended = "threw TimeoutException";
                }
                if (Thread.interrupted()) {
                    throw new AssertionError("a late timeout interrupt reached a call that finished at its " + timeoutMs
                            + " ms timeout: it " + ended + " with the interrupt flag set after " + attempts.get()
                            + " attempts in round " + round);
                }
            }
        });
        return values.sum();
    }

    @Test
    void aCallFinishingAtItsTimeoutIsInterruptedAfterItReturned() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(SPIN_MS, 60));
        assertTrue(causeChain(thrown).contains("a late timeout interrupt reached a call that finished at its 10 ms timeout"),
                causeChain(thrown));
    }

    @Test
    void aTimeoutWithAMarginLetsEveryCallReturnItsValue() throws Throwable {
        int rounds = 10;
        assertEquals((long) THREADS * CALLS * rounds, run(1_000, rounds));
    }
}
