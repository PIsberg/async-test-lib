package com.example.regressions.faulttolerance;

// caught-by #2018: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import io.smallrye.faulttolerance.api.Guard;
import org.eclipse.microprofile.faulttolerance.exceptions.TimeoutException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.temporal.ChronoUnit;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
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
 * calls a round; a first attempt spins for the timeout plus an offset plus 0 to 200 microseconds, the
 * spread the report used, and a retry returns at once. The offset tracks where the timer actually
 * fires (see {@link #track}): with a fixed 0 to 200, a 4-core CI runner whose timer thread fired
 * later than that let every action finish first and ran 24,000 calls with no timeout to race. Every call must end with its value or the documented
 * {@code TimeoutException}, and never with the caller interrupted. This allows 150 rounds (60,000
 * calls), and the runner stops at the first failing round: with 60 rounds (24,000 calls) a 4-core CI
 * runner missed the race in 3 of 23 runs, though its first attempts sat on the timer's median (12,000
 * of 24,000 timed out), about two late interrupts per 24,000 calls. The twin is the same workload with a
 * 1,000 ms timeout, a margin no attempt reaches, and every call must return its value.
 */
class TimeoutEdgeInterruptTest {

    private static final int THREADS = 8;
    private static final int CALLS = 50;
    private static final long SPIN_MS = 10;
    /** The spread of a first attempt's end around the offset, as in the report. */
    private static final long SPREAD_MICROS = 200;
    /** How far the offset moves after each first attempt. */
    private static final long STEP_MICROS = 5;

    /** What the first attempts saw: how many timed out, of how many, and where the offset ended. */
    record Edge(long values, int timedOut, int firstAttempts, long offsetMicros) {
        @Override
        public String toString() {
            return timedOut + " of " + firstAttempts + " first attempts timed out, offset ended at " + offsetMicros + " us";
        }
    }

    private static Edge run(long timeoutMs, int rounds, boolean trackTimer, java.util.function.Consumer<Edge> seen)
            throws Throwable {
        Guard guard = Guard.create()
                .withRetry().maxRetries(2).delay(0, ChronoUnit.MILLIS).done()
                .withTimeout().duration(timeoutMs, ChronoUnit.MILLIS).done()
                .build();
        AtomicInteger bodies = new AtomicInteger();
        LongAdder values = new LongAdder();
        AtomicLong offset = new AtomicLong();
        AtomicInteger timedOut = new AtomicInteger();
        AtomicInteger firstAttempts = new AtomicInteger();
        try {
        Usefulness.run(config(THREADS, rounds).build(), () -> {
            int round = bodies.getAndIncrement() / THREADS;
            for (int i = 0; i < CALLS; i++) {
                long spinNanos = SPIN_MS * 1_000_000L
                        + 1_000L * (offset.get() + ThreadLocalRandom.current().nextLong(0, SPREAD_MICROS));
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
                    track(trackTimer, attempts.get() > 1, offset, timedOut, firstAttempts);
                } catch (InterruptedException e) {
                    Thread.interrupted();
                    throw new AssertionError("a late timeout interrupt reached a call that finished at its " + timeoutMs
                            + " ms timeout: it threw InterruptedException after " + attempts.get() + " attempts in round "
                            + round, e);
                } catch (TimeoutException documented) {
                    ended = "threw TimeoutException";
                    track(trackTimer, true, offset, timedOut, firstAttempts);
                }
                if (Thread.interrupted()) {
                    throw new AssertionError("a late timeout interrupt reached a call that finished at its " + timeoutMs
                            + " ms timeout: it " + ended + " with the interrupt flag set after " + attempts.get()
                            + " attempts in round " + round);
                }
            }
        });
        } finally {
            seen.accept(new Edge(values.sum(), timedOut.get(), firstAttempts.get(), offset.get()));
        }
        return new Edge(values.sum(), timedOut.get(), firstAttempts.get(), offset.get());
    }

    /**
     * Moves the offset towards the point where the timer actually fires: earlier after a first attempt
     * the timer beat, later after one that beat the timer. The first attempts then end around the
     * median firing time, on a 4-core runner whose starved timer fires milliseconds late as much as
     * on a quiet machine, so the race the report describes has a window to land in.
     */
    private static void track(boolean trackTimer, boolean timerWon, AtomicLong offset, AtomicInteger timedOut,
                              AtomicInteger firstAttempts) {
        firstAttempts.incrementAndGet();
        if (timerWon) {
            timedOut.incrementAndGet();
        }
        if (trackTimer) {
            offset.addAndGet(timerWon ? -STEP_MICROS : STEP_MICROS);
        }
    }

    @Test
    @Tag("async-finding-2018")
    void aCallFinishingAtItsTimeoutIsInterruptedAfterItReturned() {
        Throwable thrown = assertThrows(Throwable.class,
                () -> run(SPIN_MS, 150, true, edge -> System.out.println("Timeout edge: " + edge)));
        System.out.println("Seen: " + causeChain(thrown).lines().findFirst().orElse(""));
        assertTrue(causeChain(thrown).contains("a late timeout interrupt reached a call that finished at its 10 ms timeout"),
                causeChain(thrown));
    }

    @Test
    void aTimeoutWithAMarginLetsEveryCallReturnItsValue() throws Throwable {
        int rounds = 10;
        Edge edge = run(1_000, rounds, false, e -> { });
        assertEquals((long) THREADS * CALLS * rounds, edge.values());
        assertEquals(0, edge.timedOut(), "first attempts that timed out with a 1,000 ms margin");
    }
}
