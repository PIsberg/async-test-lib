package se.deversity.asynctest.runner;

import org.jspecify.annotations.Nullable;

import java.io.InterruptedIOException;
import java.nio.channels.ClosedByInterruptException;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * {@code @AsyncTest(injectInterrupts = true)} (#2041): in each round, interrupts one worker while it
 * waits inside its body, and judges what the body did with the interrupt.
 *
 * <p>The round's replay seed picks the worker and a delay within the time that worker's slot took
 * in the previous round. The injector thread starts when the round opens, before the workers are
 * released, and polls until its target enters its body: started on the target instead, it made the
 * target reach its body about 100 microseconds after its peers, so a body that hands out roles by
 * arrival gave the target the same role every round (#2092). The target now only publishes when its
 * body started. From then on the injector interrupts the worker the first
 * time it finds it {@code WAITING} or {@code TIMED_WAITING} in the body's own code: the first
 * frame outside the JDK must not be the runner's or {@code AsyncTestContext}'s, so a rendezvous or
 * the wait for an async body's stage is never interrupted. A worker that never waits after the
 * delay is not interrupted that round.
 *
 * <p>When the body ends, an interrupted worker passes when its body threw an exception (a library
 * may wrap the interrupt in its own), or an error carrying an {@link InterruptedException},
 * {@link InterruptedIOException} or {@link ClosedByInterruptException} in its cause chain, or
 * returned with the interrupt flag still set: each way its caller learns of the interrupt. A body that returned normally with
 * the flag cleared lost it, and fails the round naming where the worker waited. The flag is cleared
 * before the worker runs another round. A run in which no worker was interrupted fails, since it
 * checked nothing.
 */
final class InterruptInjection {

    private static final int ARMED = 0;
    private static final int FIRING = 1;
    private static final int DELIVERED = 2;
    private static final int DONE = 3;

    /** How often the injector looks at the worker. */
    private static final long POLL_NANOS = 50_000L;

    /** Per worker slot, how long its last body took, so the next draw spans the body. */
    private final AtomicLongArray bodyNanos;
    private final AtomicInteger delivered = new AtomicInteger();
    /** Told the worker a round interrupts, right before the interrupt, and {@code null} as each round opens. */
    private final Consumer<@Nullable Thread> interrupting;

    /**
     * @param workers      the run's worker count
     * @param interrupting told which worker is interrupted, for {@code AsyncTestContext.interruptInjected()} (#2078)
     */
    InterruptInjection(int workers, Consumer<@Nullable Thread> interrupting) {
        this.bodyNanos = new AtomicLongArray(workers);
        this.interrupting = interrupting;
    }

    /** {@return how many interrupts the run delivered} */
    int delivered() {
        return delivered.get();
    }

    /** {@return the error for a run that delivered none} */
    AssertionError noneDelivered(int rounds) {
        return new AssertionError("injectInterrupts = true delivered no interrupt in " + rounds + " rounds: no worker"
                + " waited inside its body (a sleep, wait, park, blocking queue or lock) after the drawn delay, so"
                + " nothing checked that the body passes an interrupt on (#2041)");
    }

    /** {@return the injection for one round} Close it in a {@code finally}. */
    RoundInjection open(long seed, int round) {
        interrupting.accept(null); // a pool thread told in one round runs another worker's body in the next
        SplittableRandom random = new SplittableRandom(seed);
        int target = random.nextInt(bodyNanos.length());
        long last = bodyNanos.get(target);
        return new RoundInjection(target, last > 0 ? random.nextLong(last) : 0L, round);
    }

    /** One round's injection: one target worker, one interrupt at most. */
    final class RoundInjection {
        private final int target;
        private final long delayNanos;
        private final int round;
        private final AtomicInteger state = new AtomicInteger(ARMED);
        private final Thread injector;
        /** Set once by the target's {@link #enter}, after {@link #due}; the injector waits for it. */
        private volatile @Nullable Thread worker;
        private volatile long due;
        private volatile String site = "an unknown call";
        /** Set by the injector right after the interrupt, for the round's narrative. */
        private volatile boolean landed;

        RoundInjection(int target, long delayNanos, int round) {
            this.target = target;
            this.delayNanos = delayNanos;
            this.round = round;
            this.injector = new Thread(this::inject, "asynctest-interrupt-injector");
            injector.setDaemon(true);
            injector.start(); // here, before the barrier, so the target pays two volatile writes and not a thread start
        }

        /**
         * Called by a worker right before its body.
         *
         * @param slot       the worker's slot
         * @param startNanos when its body starts
         */
        void enter(int slot, long startNanos) {
            if (slot != target) {
                return;
            }
            due = startNanos + delayNanos;
            worker = Thread.currentThread(); // publishes due with it; the injector polls for it
        }

        private void inject() {
            Thread worker;
            while ((worker = this.worker) == null) {
                if (state.get() != ARMED) {
                    return; // the round ended before its target entered its body
                }
                // Polled, not unparked: an unpark in enter() would be one more call its peers do not make.
                LockSupport.parkNanos(this, POLL_NANOS);
            }
            long due = this.due;
            while (state.get() == ARMED) {
                if (System.nanoTime() - due >= 0) {
                    Thread.State s = worker.getState();
                    if (s == Thread.State.WAITING || s == Thread.State.TIMED_WAITING) {
                        String where = bodyWait(worker.getStackTrace());
                        if (where != null && state.compareAndSet(ARMED, FIRING)) {
                            site = where;
                            landed = true; // before the interrupt, so a narrative read after it never misses one
                            interrupting.accept(worker); // likewise, so a body that saw the interrupt is told
                            worker.interrupt();
                            delivered.incrementAndGet();
                            state.set(DELIVERED);
                            return;
                        }
                    }
                }
                LockSupport.parkNanos(POLL_NANOS);
            }
        }

        /**
         * Called by a worker right after its body, on every path.
         *
         * @param slot       the worker's slot
         * @param startNanos when its body started
         * @param thrown     what the body threw, or {@code null}
         * @return what the round should record for this body: {@code thrown}, nothing when it was
         *         the interrupt passed on, or the lost-interrupt error
         */
        @Nullable Throwable leave(int slot, long startNanos, @Nullable Throwable thrown) {
            // A body that threw an exception, or an error carrying the interruption, passed it on.
            bodyNanos.set(slot, System.nanoTime() - startNanos);
            if (slot != target) {
                return thrown;
            }
            boolean interrupted = false;
            if (!state.compareAndSet(ARMED, DONE)) {
                // Either the injector is delivering (FIRING, then DELIVERED) or close() ended the
                // injection when the round timed out (DONE), and then no interrupt is coming.
                int s;
                while ((s = state.get()) == FIRING) {
                    Thread.onSpinWait();
                }
                interrupted = s == DELIVERED;
                state.set(DONE);
            }
            joinInjector();
            if (!interrupted) {
                return thrown;
            }
            boolean flagKept = Thread.interrupted(); // cleared here, so no later round inherits it
            if (thrown != null) {
                return passedOn(thrown) ? null : thrown;
            }
            if (flagKept) {
                return null;
            }
            return new AssertionError("An interrupt delivered to worker " + target + " while it waited in " + site
                    + " was lost in round " + round + ": the body returned normally with the interrupt flag cleared."
                    + " An interrupted caller must learn of it: rethrow InterruptedException, or restore the flag"
                    + " with Thread.currentThread().interrupt() (injectInterrupts = true, #2041)");
        }

        /** {@return the worker slot the round's seed drew, for {@code runner.interrupt} (#2079)} */
        int target() {
            return target;
        }

        /**
         * {@return whether the round's interrupt was sent, for {@code runner.interrupt} (#2079)} Read
         * after {@link #close}, which waits up to 1 s for the injector to end.
         */
        boolean landed() {
            return landed;
        }

        /** {@return the wait the round's interrupt reached, or {@code none}, for {@code runner.interrupt} (#2079)} */
        String siteOrNone() {
            return landed ? site : "none";
        }

        /** Ends the round's injection, for a round that failed before its target left. */
        void close() {
            state.compareAndSet(ARMED, DONE);
            joinInjector();
        }

        private void joinInjector() {
            LockSupport.unpark(injector); // one still parked for a target that never entered sees DONE
            try {
                injector.join(1_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * {@return where a worker waits, as "the JDK call from the body frame"} or {@code null} when
     * the first frame outside the JDK is the runner's own: a rendezvous, a schedule, an async
     * body's stage. An agent hook that makes the call for the body is passed over.
     */
    static @Nullable String bodyWait(StackTraceElement[] stack) {
        String call = null;
        for (int i = 0; i < stack.length; i++) {
            String cls = stack[i].getClassName();
            if (cls.startsWith("java.") || cls.startsWith("jdk.") || cls.startsWith("sun.")) {
                continue;
            }
            if (call == null) {
                call = i > 0 ? simple(stack[i - 1].getClassName()) + "." + stack[i - 1].getMethodName() : "a call";
            }
            if (cls.startsWith("se.deversity.asynctest.Agent") && cls.endsWith("Hooks")) {
                continue;
            }
            if (cls.startsWith("se.deversity.asynctest.runner.") || cls.startsWith("se.deversity.asynctest.telemetry.")
                    || "se.deversity.asynctest.AsyncTestContext".equals(cls)) {
                return null;
            }
            return call + " called from " + simple(cls) + "." + stack[i].getMethodName()
                    + "(" + stack[i].getFileName() + ":" + stack[i].getLineNumber() + ")";
        }
        return null;
    }

    private static String simple(String className) {
        return className.substring(className.lastIndexOf('.') + 1);
    }

    /**
     * {@return whether {@code thrown} tells the caller of the interrupt} Any exception does: a
     * library may wrap the interrupt in its own (a failed RPC, a {@code SolrException}), and the
     * caller learns that the call did not complete. An {@link Error}, such as the test's own
     * assertion, does only when it carries an interruption in its cause chain.
     */
    static boolean passedOn(Throwable thrown) {
        if (thrown instanceof Exception) {
            return true;
        }
        int depth = 0;
        for (Throwable t = thrown; t != null && depth < 32; t = t.getCause(), depth++) {
            if (t instanceof InterruptedException || t instanceof InterruptedIOException
                    || t instanceof ClosedByInterruptException) {
                return true;
            }
        }
        return false;
    }
}
