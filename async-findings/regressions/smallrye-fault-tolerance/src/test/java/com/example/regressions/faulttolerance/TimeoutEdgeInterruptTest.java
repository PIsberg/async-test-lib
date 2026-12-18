package com.example.regressions.faulttolerance;

// caught-by #2018: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import io.smallrye.faulttolerance.api.Guard;
import org.eclipse.microprofile.faulttolerance.exceptions.TimeoutException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.temporal.ChronoUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
 * <p>That window is a few instructions on the thread that runs the timeout, and waiting for a stall to
 * land in it let whole CI runs pass without the defect, one of them 42,800 calls long (#2075). So each
 * call is made by a {@link Caller}, whose {@code interrupt()} is where that thread is once it has won:
 * it lets the action return, waits until the caller has parked, and only then interrupts. The thread
 * may be descheduled there for as long, so this is an order a loaded machine can produce by itself.
 *
 * <p>A call can still escape: the retry runs on the thread that timed the call out, and when it
 * completes the result before the interrupted caller wakes, the caller returns its value. Pinned to one
 * core that was up to 3 of a round's 8 calls, which is why there are {@value #ROUNDS} rounds; the runner
 * stops at the first failing one.
 *
 * <p>One shared guard, retry 2 and a 10 ms timeout, as in the report. Every call must end with its
 * value or the documented {@code TimeoutException}, and never with the caller interrupted. One twin
 * has the timeout win every call too, but interrupts while the action still waits, so the two runs
 * differ only in where the interrupt lands. The other gives an action that returns at once a 1,000 ms
 * timeout, so the timeout never wins and every call must return its value.
 */
class TimeoutEdgeInterruptTest {

    private static final int THREADS = 8;
    private static final int ROUNDS = 10;
    private static final long TIMEOUT_MS = 10;
    /** How long an action waits for the timeout; reaching it fails the call. */
    private static final long TIMEOUT_PATIENCE_S = 20;
    /**
     * How long an interrupt waits for the caller to park. A library that has the caller wait for the
     * interrupt instead never parks it, and gets its interrupt after this, with nothing to report.
     */
    private static final long PARK_PATIENCE_S = 2;

    /** Where the timeout's interrupt reaches a call. */
    private enum Interrupt {
        /** The action returns at once, so no timeout wins. */
        NONE,
        /** While the action is still waiting. */
        ON_TIME,
        /** After the action returned and the caller parked. */
        LATE
    }

    /** What a run's calls saw: how many returned their value, and how many a timeout interrupted. */
    private record Seen(long values, long interrupted) { }

    /** Makes one guarded call, and decides when an interrupt of itself arrives. */
    private static final class Caller extends Thread {
        private final Guard guard;
        private final Interrupt when;
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger attempts = new AtomicInteger();
        private volatile boolean interruptedByTimeout;
        private volatile boolean actionReturned;
        private volatile Throwable failure;
        private boolean gotValue;

        Caller(Guard guard, Interrupt when) {
            this.guard = guard;
            this.when = when;
            setDaemon(true);
        }

        @Override
        public void interrupt() {
            interruptedByTimeout = true;
            if (when == Interrupt.LATE) {
                release.countDown();
                long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(PARK_PATIENCE_S);
                while (isAlive() && !(actionReturned && getState() == State.WAITING) && System.nanoTime() < giveUp) {
                    Thread.onSpinWait();
                }
            }
            super.interrupt();
        }

        @Override
        public void run() {
            String ended;
            try {
                guard.call(() -> {
                    if (attempts.getAndIncrement() == 0 && when != Interrupt.NONE
                            && !release.await(TIMEOUT_PATIENCE_S, TimeUnit.SECONDS)) {
                        throw new AssertionError("no timeout interrupted a call that outlived its own");
                    }
                    actionReturned = true;
                    return 1;
                }, Integer.class);
                gotValue = true;
                ended = "returned its value";
            } catch (TimeoutException documented) {
                ended = "threw TimeoutException";
            } catch (InterruptedException late) {
                failure = new AssertionError("a late timeout interrupt reached a call that had finished: it threw "
                        + "InterruptedException", late);
                return;
            } catch (Throwable other) {
                failure = other;
                return;
            }
            if (Thread.interrupted()) {
                failure = new AssertionError("a late timeout interrupt reached a call that had finished: it "
                        + ended + " with the interrupt flag set");
            }
        }
    }

    /** {@return what the calls saw} Throws what the first failing call ended with. */
    private static Seen run(long timeoutMs, Interrupt when) throws Throwable {
        Guard guard = Guard.create()
                .withRetry().maxRetries(2).delay(0, ChronoUnit.MILLIS).done()
                .withTimeout().duration(timeoutMs, ChronoUnit.MILLIS).done()
                .build();
        LongAdder values = new LongAdder();
        LongAdder interrupted = new LongAdder();
        Usefulness.run(config(THREADS, ROUNDS).build(), () -> {
            Caller caller = new Caller(guard, when);
            caller.start();
            caller.join();
            if (caller.failure != null) {
                throw caller.failure;
            }
            if (caller.gotValue) {
                values.increment();
            }
            if (caller.interruptedByTimeout) {
                interrupted.increment();
            }
        });
        return new Seen(values.sum(), interrupted.sum());
    }

    @Test
    @Tag("async-finding-2018")
    void aCallFinishingAtItsTimeoutIsInterruptedAfterItReturned() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(TIMEOUT_MS, Interrupt.LATE));
        System.out.println("Seen: " + causeChain(thrown).lines().findFirst().orElse(""));
        assertTrue(causeChain(thrown).contains("a late timeout interrupt reached a call that had finished"),
                causeChain(thrown));
    }

    /** The same calls and the same timeout: an interrupt that arrives on time ends every call as documented. */
    @Test
    void anInterruptThatArrivesOnTimeEndsNoCallEarly() throws Throwable {
        assertEquals((long) THREADS * ROUNDS, run(TIMEOUT_MS, Interrupt.ON_TIME).interrupted());
    }

    @Test
    void aTimeoutWithAMarginLetsEveryCallReturnItsValue() throws Throwable {
        assertEquals(new Seen((long) THREADS * ROUNDS, 0), run(1_000, Interrupt.NONE));
    }
}
