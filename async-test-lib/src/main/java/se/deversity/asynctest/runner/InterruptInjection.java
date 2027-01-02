package se.deversity.asynctest.runner;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.SiteCapture;

import java.io.InterruptedIOException;
import java.nio.channels.ClosedByInterruptException;
import java.util.Queue;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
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
 *
 * <p>With the agent attached the interrupt can also reach a value-returning task (a {@code Callable}
 * or {@code Supplier}) the target worker handed to a pool (#2077), while the task waits in its own
 * code. A {@code Runnable} is left alone: returning on an interrupt is how a loop task stops, and it
 * hands nobody a value. Odd rounds look for the waiting worker first and then
 * for such a task; even rounds look for the task, and once a worker of the run has handed one to a
 * pool, only for a task, since a worker waiting for its task's result is already waiting before the
 * task reaches its own wait. A task is judged when it ends: one that returned a value
 * normally with the flag cleared lost the interrupt, since its future hands that value to its reader
 * with nothing saying it was interrupted. That fails the round it ends in, or the run when it ends
 * before the run's last check; one still running then is not judged. The flag is cleared after. Only tasks handed through a woven
 * submit or execute are seen; a thread the body starts is not interrupted, since nothing it returns
 * says whether it passed the interrupt on.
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
    /** Given what follows the round's handed tasks as it opens, and {@code null} as it closes (#2077). */
    private final Consumer<@Nullable Function<Thread, @Nullable Consumer<@Nullable Throwable>>> tasks;
    /**
     * Whether a worker of this run has handed a task to a pool: from then on a task-first round
     * interrupts only a task, since its worker waits for the task before the task reaches its wait.
     */
    private volatile boolean handsTasks;
    /** The first interrupt a task lost, until the runner takes it. */
    private final AtomicReference<@Nullable AssertionError> taskLoss = new AtomicReference<>();

    /**
     * @param workers      the run's worker count
     * @param interrupting told which worker is interrupted, for {@code AsyncTestContext.interruptInjected()} (#2078)
     * @param tasks        given what follows the tasks a round's workers hand to a pool (#2077)
     */
    InterruptInjection(int workers, Consumer<@Nullable Thread> interrupting,
                       Consumer<@Nullable Function<Thread, @Nullable Consumer<@Nullable Throwable>>> tasks) {
        this.bodyNanos = new AtomicLongArray(workers);
        this.interrupting = interrupting;
        this.tasks = tasks;
    }

    /** {@return the first interrupt a handed task lost since the last call, or {@code null}} (#2077) */
    @Nullable AssertionError takeTaskLoss() {
        return taskLoss.getAndSet(null);
    }

    /** {@return how many interrupts the run delivered} */
    int delivered() {
        return delivered.get();
    }

    /** {@return the error for a run that delivered none} */
    AssertionError noneDelivered(int rounds) {
        return new AssertionError("injectInterrupts = true delivered no interrupt in " + rounds + " rounds: no worker"
                + " waited inside its body (a sleep, wait, park, blocking queue or lock) after the drawn delay, and no"
                + " task it handed to a pool waited in its own code, so nothing checked that an interrupt is passed"
                + " on (#2041)");
    }

    /** {@return the injection for one round} Close it in a {@code finally}. */
    RoundInjection open(long seed, int round) {
        interrupting.accept(null); // a pool thread told in one round runs another worker's body in the next
        SplittableRandom random = new SplittableRandom(seed);
        int target = random.nextInt(bodyNanos.length());
        long last = bodyNanos.get(target);
        RoundInjection injection = new RoundInjection(target, last > 0 ? random.nextLong(last) : 0L, round);
        tasks.accept(injection::taskStarting);
        return injection;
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
        /** Tasks the round's workers handed to a pool, running now (#2077). */
        private final Queue<RunningTask> running = new ConcurrentLinkedQueue<>();
        /** Whether this round looks for a waiting task before the waiting worker: even rounds do. */
        private final boolean taskFirst;
        /** The task the interrupt went to, or {@code null} when it went to the worker or nowhere. */
        private volatile @Nullable RunningTask interruptedTask;

        RoundInjection(int target, long delayNanos, int round) {
            this.target = target;
            this.delayNanos = delayNanos;
            this.round = round;
            this.taskFirst = round % 2 == 0;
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
                if (System.nanoTime() - due >= 0 && fired(worker)) {
                    return;
                }
                LockSupport.parkNanos(POLL_NANOS);
            }
        }

        /** {@return whether it interrupted {@code worker} or a task it handed to a pool} */
        private boolean fired(Thread worker) {
            if (!taskFirst) {
                return atWorker(worker) || atTask(worker);
            }
            return handsTasks ? atTask(worker) : atTask(worker) || atWorker(worker);
        }

        /** {@return whether it interrupted {@code worker}, found waiting in its body} */
        private boolean atWorker(Thread worker) {
            String where = waitingAt(worker);
            return where != null && fire(worker, where, null);
        }

        /** {@return whether it interrupted a task {@code worker} handed to a pool, found waiting in its own code} */
        private boolean atTask(Thread worker) {
            for (RunningTask task : running) {
                if (task.submitter == worker) { // NOPMD CompareObjectsWithEquals - this very thread
                    String where = waitingAt(task.runner);
                    if (where != null) {
                        // Under the task's lock: a task that has ended may be running the pool's next one.
                        synchronized (task) {
                            if (!task.ended) {
                                return fire(task.runner, where + " in a task worker " + target + " handed to a pool", task);
                            }
                        }
                    }
                }
            }
            return false;
        }

        /** {@return where {@code thread} waits in code of the test's, or {@code null}} */
        private @Nullable String waitingAt(Thread thread) {
            Thread.State s = thread.getState();
            return s == Thread.State.WAITING || s == Thread.State.TIMED_WAITING ? bodyWait(SiteCapture.stackOf(thread)) : null;
        }

        private boolean fire(Thread thread, String where, @Nullable RunningTask task) {
            if (!state.compareAndSet(ARMED, FIRING)) {
                return false;
            }
            site = where;
            interruptedTask = task; // before the interrupt, so the task's end finds it
            landed = true; // before the interrupt, so a narrative read after it never misses one
            interrupting.accept(thread); // likewise, so a body that saw the interrupt is told
            thread.interrupt();
            delivered.incrementAndGet();
            state.set(DELIVERED);
            return true;
        }

        /**
         * {@return what to tell when the task ends, or {@code null}} Called on the thread about to
         * run a task {@code submitter} handed to a pool; follows it only while this round may still
         * interrupt.
         */
        @Nullable Consumer<@Nullable Throwable> taskStarting(Thread submitter) {
            if (submitter == Thread.currentThread()) { // NOPMD CompareObjectsWithEquals - this very thread
                return null; // run inline on the worker (CallerRunsPolicy): the worker's judgement covers it
            }
            handsTasks = true; // also for a task the pool starts after the round's interrupt went to its worker
            if (state.get() != ARMED) {
                return null;
            }
            RunningTask task = new RunningTask(submitter, Thread.currentThread());
            running.add(task);
            return task;
        }

        /** A task a worker handed to a pool, while it runs; told what it threw when it ends. */
        private final class RunningTask implements Consumer<@Nullable Throwable> {
            final Thread submitter;
            final Thread runner;
            /** Set under this task's lock when it ends; the injector interrupts it only before. */
            boolean ended;

            RunningTask(Thread submitter, Thread runner) {
                this.submitter = submitter;
                this.runner = runner;
            }

            @Override
            public void accept(@Nullable Throwable thrown) {
                running.remove(this);
                synchronized (this) {
                    ended = true;
                }
                if (interruptedTask != this) { // NOPMD CompareObjectsWithEquals - this very task
                    return;
                }
                while (state.get() == FIRING) {
                    Thread.onSpinWait();
                }
                // Cleared here: ForkJoinPool on JDK 21 hands a kept flag to the thread's next task.
                boolean flagKept = Thread.interrupted();
                // Thrown, the future fails and its reader learns: an exception passes the interrupt
                // on, and an error is the task's own failure, which the pool already reports.
                if (thrown != null || flagKept) {
                    return;
                }
                taskLoss.compareAndSet(null, new AssertionError("An interrupt delivered while it waited in " + site
                        + " was lost in round " + round + ": the task returned a value normally with the interrupt"
                        + " flag cleared, so whoever reads its future takes a value computed through an interrupted"
                        + " wait, with nothing saying it was interrupted. An interrupted task must say so: let"
                        + " InterruptedException out, or restore the flag with Thread.currentThread().interrupt()"
                        + " (injectInterrupts = true, #2077)"));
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
            boolean toTask = false;
            if (!state.compareAndSet(ARMED, DONE)) {
                // Either the injector is delivering (FIRING, then DELIVERED) or close() ended the
                // injection when the round timed out (DONE), and then no interrupt is coming.
                int s;
                while ((s = state.get()) == FIRING) {
                    Thread.onSpinWait();
                }
                toTask = s == DELIVERED && interruptedTask != null; // a task's is judged when it ends
                interrupted = s == DELIVERED && !toTask;
                state.set(DONE);
            }
            joinInjector();
            if (toTask) {
                // The body reads its task's future: an exception from it is the interrupt passed on.
                return thrown != null && passedOn(thrown) ? null : thrown;
            }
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
            tasks.accept(null);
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
