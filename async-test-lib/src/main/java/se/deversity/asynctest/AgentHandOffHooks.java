package se.deversity.asynctest;

import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.TimerTask;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.FinishedFutures.Outcome;
import se.deversity.asynctest.diagnostics.BlockingCleanerActionDetector;
import se.deversity.asynctest.diagnostics.CarriedLocks;
import se.deversity.asynctest.diagnostics.CleanerSelfReferenceLeakDetector;
import se.deversity.asynctest.diagnostics.CompletableFutureBlockingCallbackDetector;
import se.deversity.asynctest.diagnostics.CompletableFutureCompleteUnderLockDetector;
import se.deversity.asynctest.diagnostics.CompletableFutureCommonPoolBlockingDetector;
import se.deversity.asynctest.diagnostics.FunctionNames;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.LockOrderValidator;
import se.deversity.asynctest.diagnostics.MissedSignalDetector;
import se.deversity.asynctest.diagnostics.WeakInstances;
import se.deversity.asynctest.telemetry.ControlledSchedule;
import se.deversity.asynctest.telemetry.Perturbation;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

/**
 * The wrappers {@link AgentConcurrencyUtilHooks} hands to executors and {@code CompletableFuture}
 * stages, and the per-thread record of what this thread submitted (#741, #1213).
 *
 * <p>Split out of {@code AgentConcurrencyUtilHooks} so that class holds the woven entry points and
 * this one the hand-off machinery behind them. Nothing here is called from woven bytecode, so none
 * of it is bound by the hooks' {@code @AIContract}; the hooks reach these types by import.
 *
 * <p>The {@code Agent*Hooks} name is load-bearing although nothing here is a hook. {@code
 * SiteCapture} skips the frames of an {@code Agent*Hooks} class and its nested classes, so a
 * finding raised under {@code HandedTask.run()} still names the user's line, not this file; and
 * {@code DetectorFeedCoverageTest} and {@code DetectorConditionalInsertTest} scan only {@code
 * Agent*Hooks.java} sources, so a detector accessor or a registration added here stays in their
 * scope.
 */
final class AgentHandOffHooks {

    private AgentHandOffHooks() {
    }

    /**
     * {@return what a woven {@code Cleaner.register} registers for {@code action}} One that marks it while it runs, if the
     * run hears that (#2233).
     *
     * @param object the object whose collection starts the action, which the action may not hold (#2324)
     * @param action what the program gave, {@code null} for the Cleaner to refuse
     */
    static Runnable registered(Object object, Runnable action) {
        CleanerSelfReferenceLeakDetector held = AsyncTestContext.currentCleanerSelfReferenceLeakDetector();
        if (held != null) {
            held.recordRegistration(object, action);
        }
        BlockingCleanerActionDetector blocking = AsyncTestContext.currentBlockingCleanerActionDetector();
        return blocking == null || action == null ? action : blocking.watch(action);
    }

    /** {@return the pool that may cancel a task given to {@code scheduler}: the one behind a wrapper, which the program may drop} */
    private static WeakReference<ExecutorService> stops(ExecutorService scheduler) {
        return new WeakReference<>(EndedPools.endedInto(scheduler) instanceof ExecutorService behind ? behind : scheduler);
    }

    /**
     * The futures an {@code allOf}, an {@code anyOf} or a copy waits for. An {@code allOf} completes only once
     * they all have, so observing it observes every one of them. An
     * {@code anyOf} completes once one of them has, so observing it observes the ones that are
     * done when the observer looks: reading that a child is done is the read a join of it would
     * make, whichever child completed the {@code anyOf}. Neither holds when a cancel, a timeout or a
     * {@code complete} made it done ({@link FinishedFutures}). What is known of each child is looked up when
     * {@code allOf} is called, because a thread remembers only its last {@link Submissions#MAX_KEPT}
     * submissions.
     */
    static final class HandedAll extends Handed {

        HandedAll(CompletableFuture<?>[] children) {
            this(children, false);
        }

        /**
         * @param children    the futures waited for
         * @param onlyTheDone whether observing this observes only the children already done, as
         *                    for an {@code anyOf}
         */
        HandedAll(CompletableFuture<?>[] children, boolean onlyTheDone) {
            super(new Outcome(onlyTheDone));
            follow((Object[]) children.clone());
        }
    }

    /**
     * Work handed to another thread, or to a later moment, and the {@link Outcome} its future has: the stamp of
     * the thread that ran it, taken when it finished, is what a get or join of the future receives (#741).
     */
    abstract static class Handed {

        /** Where task tokens come from; unique in the JVM, which is what the bridge matches on. */
        static final AtomicLong TOKENS = new AtomicLong();

        final Outcome outcome;

        /**
         * The futures {@link #outcome} follows. It names them weakly, and what a woven {@code complete} released
         * to one is collected with it, so they are held here for as long as the work is.
         */
        @SuppressWarnings({"UnusedVariable", "PMD.UnusedPrivateField", "PMD.SingularField"})
        private @Nullable Object[] followed = {};

        /** Work that is one task, whose end makes its future done. */
        Handed() {
            this(new Outcome(false));
        }

        Handed(Outcome outcome) {
            this.outcome = outcome;
        }

        /** Says which futures make the one in front of this work done, as the calling thread knows them. */
        final void follow(@Nullable Object... futures) {
            followed = futures;
            outcome.follow(FinishedFutures.of(futures));
        }
    }

    /**
     * A submitted task carrying the submitter's clock to the thread that runs it, and that
     * thread's clock back to whoever gets the result (#741).
     *
     * <p>The executor hands the task over in JDK code the agent does not weave, so neither end
     * has an object to name at the moment it happens; the wrapper is that object. It takes the
     * submitter's stamp when it is made, which the running thread receives before the task, and
     * takes the running thread's stamp when the task ends, before the executor completes the
     * future, so a get that returned finds it. It also carries a token the telemetry bridge
     * attributes the task by: the submitter publishes it when the wrapper is made, and the running
     * thread publishes it around the task, so a task a worker submitted is judged as part of the
     * worker's run while it runs, and the pool thread is not before or after (#745). One object per
     * submission; the stamps are snapshots the threads already hold.
     */
    static final class HandedTask extends Handed implements Runnable, Callable<Object>, Supplier<Object> {

        /** The caller's task, {@code null} once it was let go of ({@link #letGo}). */
        private volatile @Nullable Object task;

        /** The task let go of, for whoever asks later what this was. */
        private volatile @Nullable WeakReference<Object> ran;

        /** Whether the task has run, and whether it will not run again: a future of the JDK's then drops it too. */
        private volatile boolean hasRun;
        private volatile boolean runsOnce;

        private final HappensBefore.Stamp submitted;
        private final long token;
        private final @Nullable AsyncTestContext submittedIn;

        /** The submitting run's lock-order validator, and the locks this task was submitted under (#2276). */
        private final @Nullable LockOrderValidator order;
        private final @Nullable CarriedLocks submittedUnder;

        /** The thread that handed this task over, when it did so in a run; for injectInterrupts (#2077). */
        private final @Nullable Thread submittedBy;

        /** The executor a woven submit gave this task to, or {@code null}. */
        @Nullable Object executor;

        /**
         * The executor whose thread runs this task, set when it starts, or {@code null}. Not {@link #executor} for a
         * task that the calling thread runs before the call that handed it over returns, under a caller-runs policy.
         */
        @Nullable Object runsOn;

        /** As {@link #runsOn}, also for a task that came through an {@code execute}, which is not judged itself. */
        private @Nullable Object threadOf;

        /** The task that the thread was running when it started this one, while it runs this ({@link #outer}). */
        private @Nullable HandedTask within;

        /** The place of this task in a woven {@code invokeAll} or {@code invokeAny}, {@code null} for any other. */
        HandedBatch.@Nullable Member member;

        /** The thread that handed this task over, and whether the call it did so with has returned; for {@link #runsOn}. */
        private final long handedOverBy = Thread.currentThread().threadId();
        private boolean handedOver;

        /** Whether the executor may run this again, for all that is known: then {@link #once} does not hold. */
        private boolean mayRunAgain;

        /**
         * The deadline a woven {@code orTimeout}, {@code completeOnTimeout} or timed {@code get} put
         * on this task, or {@code null} (#2186). Set on the submitting thread, read on the running one.
         */
        volatile AgentDeadlineHooks.@Nullable Deadline deadline;

        /**
         * The MDC and inheritable thread-local context this task was handed, or {@code null} when
         * the submitter had none or the detector is off (#2187). Set on the submitting thread.
         */
        volatile AgentContextHooks.@Nullable Carried context;

        /**
         * The executor this task ran on, given by a woven submit or execute, or {@code null}: the
         * task releases into it when it ends, which a woven {@code awaitTermination} or
         * {@code close} that saw the pool terminated acquires (#1266). Apart from
         * {@link #executor}, which a sibling-wait judgement reads and an execute leaves unset.
         */
        private @Nullable Object pool;

        /** Whether the task was handed to the common pool, and declared to the blocking detector. */
        private volatile boolean commonPool;

        /**
         * The controlled schedule's adoption of this task (#1049), taken on the submitting worker,
         * or {@code null} outside a controlled round: the task joins the round where it runs.
         */
        final @Nullable Object adoption;

        /** The perturbed round of the submitting thread (#2073), or {@code null}: the task pauses where it runs. */
        final @Nullable Object perturbed;

        /**
         * The token of the drain gate this task was scheduled for, or {@code null} (#2148): a
         * delayed re-arm made while it runs re-arms that gate, whatever object each schedule made.
         */
        @Nullable Object drainGate;

        HandedTask(Object task) {
            this(task, true);
        }

        /**
         * {@return a task that is its submitter's in everything but the controlled round and the interrupts a run
         * injects} For a hand-off whose submitter waits inside the JDK, or whose task waits for a delay: the round would
         * wait for a task that cannot start until the round goes on (#2290).
         */
        static HandedTask outsideTheRound(Object task) {
            return new HandedTask(task, false);
        }

        private HandedTask(Object task, boolean inTheRound) {
            this.task = task;
            this.submitted = HappensBefore.taskSubmitted();
            this.token = TOKENS.incrementAndGet();
            this.submittedIn = AsyncTestContext.agentContext();
            this.order = submittedIn == null ? null : submittedIn.lockOrderValidator;
            this.submittedUnder = order == null ? null : order.handingOver();
            // Only a worker's own submission can be one the interrupt injection follows (#2077): a
            // thread the run merely took on (#2253) must not switch its rounds to tasks.
            this.submittedBy = !inTheRound || submittedIn == null || !AsyncTestContext.isWorkerOf(submittedIn)
                    ? null : Thread.currentThread();
            this.adoption = inTheRound ? ControlledSchedule.submitting() : null;
            this.perturbed = Perturbation.submitting();
            TelemetryRegistry.taskSubmitted(token);
            AgentContextHooks.handOff(this);
        }

        /** {@return this task, remembering the executor it is submitted to} */
        HandedTask onExecutor(Object submittedTo) {
            executor = submittedTo;
            pool = submittedTo;
            mayRunAgain = AgentConcurrencyUtilHooks.isOpaque(submittedTo);
            return this;
        }

        /**
         * {@return this task, which ends in {@code scheduler} as {@link #endsIn} says} That may cancel it before it runs, once
         * it is shut down.
         */
        HandedTask waitsIn(ExecutorService scheduler) {
            outcome.ranUntil(submitted, stops(scheduler));
            return endsIn(scheduler);
        }

        /** {@return the executor or pool that runs this task, {@code null} when it is not known} */
        @Nullable Object pool() {
            return pool;
        }

        /** {@return the executor or pool whose thread runs this task, {@code null} when it is not known} */
        @Nullable Object threadOf() {
            return threadOf;
        }

        /** {@return the task inside which the thread runs this one, as its caller, {@code null} for none or once this is over} */
        @Nullable HandedTask outer() {
            return within;
        }

        /** {@return this task, remembering the pool it ends in, for termination only (#1266)} */
        HandedTask endsIn(Object executedBy) {
            pool = executedBy;
            return this;
        }

        /**
         * The queue a completion service puts this task's future into, or {@code null} (#2290). Weakly: the thread that
         * handed this over remembers it for a while, and the queue has every answer nobody took.
         */
        private @Nullable WeakReference<Object> completionQueue;

        /**
         * {@return this task, releasing into {@code queue} too when it ends} The future may be taken there before the
         * submit that made it has returned and could be known.
         */
        HandedTask collectedIn(Object queue) {
            completionQueue = new WeakReference<>(queue);
            return this;
        }

        /** {@return whether a completion service puts this task's future into {@code queue}} */
        boolean isCollectedIn(Object queue) {
            return completionQueue != null && completionQueue.refersTo(queue);
        }

        /** {@return this task, which the executor it goes to runs at most once: it lets go of the caller's when it ends} */
        HandedTask once() {
            runsOnce = !mayRunAgain;
            return this;
        }

        /** {@return the caller's task, {@code null} when it ran and is gone} */
        @Nullable Object task() {
            Object given = task;
            WeakReference<Object> gone = given == null ? ran : null;
            return gone == null ? given : gone.get();
        }

        /**
         * Called on the thread that handed this task over once it has {@code future} for it. What this thread
         * remembers of the future would keep the task, and all that it captured, long after it ran.
         */
        void isBehind(Object future) {
            wasHandedOver();
            // A ForkJoinTask may run again.
            if (future instanceof CompletableFuture || (future instanceof FutureTask && !mayRunAgain)) {
                runsOnce = true;
                if (hasRun) {
                    letGo();
                }
            }
        }

        /** Called on the thread that handed this task over, once the call it did so with has returned. */
        void wasHandedOver() {
            handedOver = true;
        }

        /** Whoever finds this task's future in the completion service, or in its queue, comes after the task. */
        private void leaveForItsTaker() {
            if (completionQueue != null) {
                HappensBefore.releaseVolatile(completionQueue.get(), COMPLETED);
            }
        }

        /** What the tasks of a completion service release into its queue under: nothing else the queue is used for. */
        static final String COMPLETED = "completed";

        private Object given() {
            return Objects.requireNonNull(task, "a task that runs once ran again");
        }

        private void letGo() {
            Object given = task;
            if (given != null) {
                ran = new WeakReference<>(given);
                task = null; // NOPMD NullAssignment - the point
            }
        }

        /** {@return what the calling thread was running until now, when it starts to run this} Pair with {@link #ended}. */
        private @Nullable HandedTask started() {
            HandedTask outer = AgentConcurrencyUtilHooks.RUNNING_HANDED.get();
            boolean insideItsHandOver = Thread.currentThread().threadId() == handedOverBy && !handedOver;
            if (insideItsHandOver) {
                threadOf = outer == null ? null : outer.threadOf;
                runsOn = threadOf;
            } else {
                threadOf = executor != null ? executor : pool;
                runsOn = executor;
                if (outer == null) {
                    Interrupts.worksIn(threadOf);
                }
            }
            within = outer;
            AgentConcurrencyUtilHooks.RUNNING_HANDED.set(this);
            return outer;
        }

        private void ended(@Nullable HandedTask outer) {
            AgentConcurrencyUtilHooks.RUNNING_HANDED.set(outer);
            within = null;
            hasRun = true;
            if (runsOnce) {
                letGo();
            }
        }

        /** {@return this task, remembering the drain gate its schedule opened, if any (#2148)} */
        HandedTask drains(@Nullable Object gate) {
            drainGate = gate;
            return this;
        }

        /** Not started yet: neither {@link #starting} nor {@link #abandoned} has claimed it. */
        private static final int NEW = 0;
        /** Started: it joined the controlled round where it runs. */
        private static final int STARTED = 1;
        /** Abandoned: the schedule was told it will never run. */
        private static final int ABANDONED = 2;

        private static final java.util.concurrent.atomic.AtomicIntegerFieldUpdater<HandedTask> PHASE =
                java.util.concurrent.atomic.AtomicIntegerFieldUpdater.newUpdater(HandedTask.class, "phase");

        /**
         * {@link #NEW}, {@link #STARTED} or {@link #ABANDONED}, switched once by compare-and-set, so a
         * task is either started in the schedule or abandoned to it, never both (#1514).
         */
        @SuppressWarnings("PMD.UnusedPrivateField") // read and written only through PHASE
        private volatile int phase;

        /**
         * Tells the controlled schedule this task will never run, unless it has started: its executor
         * rejected it, or its future was done before it started (#1514), cancelled while queued or
         * completed by hand, so the executor skips it. A wait for it then has nothing to wait for.
         */
        void abandoned() {
            if (PHASE.compareAndSet(this, NEW, ABANDONED)) {
                ControlledSchedule.taskAbandoned(adoption);
            }
        }

        /**
         * {@return what {@link ControlledSchedule#taskStarting} returned, or {@code null} for a task
         * already abandoned to the schedule} Such a task runs outside the round: its slot is done.
         */
        private @Nullable Object starting() {
            return PHASE.compareAndSet(this, NEW, STARTED) ? ControlledSchedule.taskStarting(adoption) : null;
        }

        /**
         * Declares this task, submitted to the common {@code ForkJoinPool}, to the detector that
         * reports a blocking call inside one; this wrapper is the identity it is tracked by.
         *
         * @return this task
         */
        HandedTask onTheCommonPool() {
            CompletableFutureCommonPoolBlockingDetector pool =
                    AsyncTestContext.currentCfCommonPoolBlockingDetector();
            if (pool != null) {
                pool.recordCommonPoolSubmission(this, Thread.currentThread(), FunctionNames.of(given()));
                commonPool = true;
            }
            return this;
        }

        /**
         * Marks this task as the one the calling thread runs, when it is a common-pool task running
         * on a common-pool worker. With parallelism 1 the JDK runs such a task on a thread of its
         * own, which starves nothing, and that thread is not a pool worker.
         *
         * @return whether it marked, so {@link #leavePool} knows to undo it
         */
        @SuppressWarnings("ReferenceEquality") // the common pool, by identity
        private boolean enterPool() {
            if (commonPool && Thread.currentThread() instanceof ForkJoinWorkerThread worker
                    && worker.getPool() == ForkJoinPool.commonPool()) { // NOPMD CompareObjectsWithEquals - the one pool, by identity
                AgentConcurrencyUtilHooks.COMMON_POOL_TASK.set(this);
                return true;
            }
            return false;
        }

        /** Undoes {@link #enterPool}, restoring whatever task the thread was running before. */
        private static void leavePool(boolean entered, @Nullable HandedTask outer) {
            if (!entered) {
                return;
            }
            if (outer == null) {
                AgentConcurrencyUtilHooks.COMMON_POOL_TASK.remove();
            } else {
                AgentConcurrencyUtilHooks.COMMON_POOL_TASK.set(outer);
            }
        }

        /**
         * Tells injectInterrupts how a value-returning task ended (#2077). A throw here, only an
         * out-of-memory error building its message, must not replace the task's own outcome or skip
         * the cleanup after it.
         */
        private static void judged(Consumer<@Nullable Throwable> interrupts, @Nullable Throwable failed) {
            try {
                interrupts.accept(failed);
            } catch (Throwable judging) { // NOPMD AvoidCatchingThrowable - the task's outcome and cleanup come first
                if (failed != null) {
                    failed.addSuppressed(judging);
                }
            }
        }

        @Override
        public void run() {
            Object scheduled = starting();
            Object paused = Perturbation.taskStarting(perturbed);
            HappensBefore.Stamp outerLaunch = HappensBefore.taskStarting(submitted);
            AsyncTestContext lentBefore = AsyncTestContext.lend(submittedIn);
            Object orderBefore = LockOrderValidator.taskStarting(order, submittedUnder);
            TelemetryRegistry.taskStarted(token);
            AgentConcurrencyUtilHooks.mdcAtTaskStart();
            AgentContextHooks.taskStarts(task(), pool);
            long taskBefore = AgentConcurrencyUtilHooks.enterTask();
            HandedTask outer = AgentConcurrencyUtilHooks.COMMON_POOL_TASK.get();
            boolean entered = enterPool();
            HandedTask outerRunning = started();
            Object window = null;
            boolean nestedPass = false;
            Object sameGate = null;
            if (drainGate != null) {
                nestedPass = outerRunning != null;
                sameGate = outerRunning != null && drainGate.equals(outerRunning.drainGate) ? drainGate : null; // a gate's token equals by identity
                window = MissedSignalDetector.agentPassStarting(nestedPass);
            }
            try {
                FutureTaskRuns.runAny((Runnable) given());
            } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - marked and rethrown as is
                // If it kills this pool thread, the death is the submitting run's (#1253).
                BodyThreadFailures.handedTaskThrew(submittedIn, thrown);
                throw thrown;
            } finally {
                ended(outerRunning);
                if (drainGate != null) {
                    // a drain pass's take window ends with it, unless an outer pass of this gate goes on (#2148)
                    MissedSignalDetector.agentPassEnded(window, nestedPass, sameGate);
                }
                leavePool(entered, outer);
                HappensBefore.release(EndedPools.endedInto(pool));
                AgentForkJoinHooks.endsInItsPool();
                leaveForItsTaker();
                outcome.finishedWith(HappensBefore.taskEnding(outerLaunch));
                TelemetryRegistry.taskEnded();
                AgentConcurrencyUtilHooks.leaveTask(taskBefore);
                AgentConcurrencyUtilHooks.mdcAtTaskEnd();
                AgentContextHooks.taskEnds();
                LockOrderValidator.taskEnded(orderBefore);
                AsyncTestContext.restoreLent(lentBefore);
                ControlledSchedule.taskEnded(scheduled);
                Perturbation.taskEnded(paused);
            }
        }

        @Override
        public @Nullable Object call() throws Exception {
            Object scheduled = starting();
            Object paused = Perturbation.taskStarting(perturbed);
            HappensBefore.Stamp outerLaunch = HappensBefore.taskStarting(submitted);
            AsyncTestContext lentBefore = AsyncTestContext.lend(submittedIn);
            Object orderBefore = LockOrderValidator.taskStarting(order, submittedUnder);
            TelemetryRegistry.taskStarted(token);
            AgentConcurrencyUtilHooks.mdcAtTaskStart();
            AgentContextHooks.taskStarts(task(), pool);
            long taskBefore = AgentConcurrencyUtilHooks.enterTask();
            HandedTask outer = AgentConcurrencyUtilHooks.COMMON_POOL_TASK.get();
            boolean entered = enterPool();
            HandedTask outerRunning = started();
            Consumer<@Nullable Throwable> interrupts = AsyncTestContext.taskStarting(submittedIn, submittedBy);
            Throwable failed = null;
            try {
                return ((Callable<?>) given()).call();
            } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - noted for the interrupt judgement and rethrown
                failed = thrown;
                throw thrown;
            } finally {
                if (interrupts != null) {
                    judged(interrupts, failed); // first, while the flag is as the task left it (#2077)
                }
                ended(outerRunning);
                leavePool(entered, outer);
                HappensBefore.release(EndedPools.endedInto(pool));
                AgentForkJoinHooks.endsInItsPool();
                leaveForItsTaker();
                outcome.finishedWith(HappensBefore.taskEnding(outerLaunch));
                TelemetryRegistry.taskEnded();
                AgentConcurrencyUtilHooks.leaveTask(taskBefore);
                AgentConcurrencyUtilHooks.mdcAtTaskEnd();
                AgentContextHooks.taskEnds();
                LockOrderValidator.taskEnded(orderBefore);
                AsyncTestContext.restoreLent(lentBefore);
                ControlledSchedule.taskEnded(scheduled);
                Perturbation.taskEnded(paused);
            }
        }

        @Override
        public @Nullable Object get() {
            Object scheduled = starting();
            Object paused = Perturbation.taskStarting(perturbed);
            HappensBefore.Stamp outerLaunch = HappensBefore.taskStarting(submitted);
            AsyncTestContext lentBefore = AsyncTestContext.lend(submittedIn);
            Object orderBefore = LockOrderValidator.taskStarting(order, submittedUnder);
            TelemetryRegistry.taskStarted(token);
            AgentConcurrencyUtilHooks.mdcAtTaskStart();
            AgentContextHooks.taskStarts(task(), pool);
            long taskBefore = AgentConcurrencyUtilHooks.enterTask();
            HandedTask outer = AgentConcurrencyUtilHooks.COMMON_POOL_TASK.get();
            boolean entered = enterPool();
            HandedTask outerRunning = started();
            Consumer<@Nullable Throwable> interrupts = AsyncTestContext.taskStarting(submittedIn, submittedBy);
            Throwable failed = null;
            try {
                return ((Supplier<?>) given()).get();
            } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - noted for the interrupt judgement and rethrown
                failed = thrown;
                throw thrown;
            } finally {
                if (interrupts != null) {
                    judged(interrupts, failed); // first, while the flag is as the task left it (#2077)
                }
                ended(outerRunning);
                leavePool(entered, outer);
                HappensBefore.release(EndedPools.endedInto(pool));
                AgentForkJoinHooks.endsInItsPool();
                leaveForItsTaker();
                outcome.finishedWith(HappensBefore.taskEnding(outerLaunch));
                TelemetryRegistry.taskEnded();
                AgentConcurrencyUtilHooks.leaveTask(taskBefore);
                AgentConcurrencyUtilHooks.mdcAtTaskEnd();
                AgentContextHooks.taskEnds();
                LockOrderValidator.taskEnded(orderBefore);
                AsyncTestContext.restoreLent(lentBefore);
                ControlledSchedule.taskEnded(scheduled);
                Perturbation.taskEnded(paused);
            }
        }

        /** The task's own, so a future that prints its task prints the caller's. */
        @Override
        public String toString() {
            Object given = task();
            return given == null ? "a task that ran" : given.toString();
        }
    }

    /**
     * {@return what watches the dependents a call that completes a future is about to run on this thread, which holds a
     * lock (#2327), or {@code null} when that is not looked for}
     *
     * @param operation the call, for the report
     */
    static CompletableFutureCompleteUnderLockDetector.@Nullable Completing completingUnderLock(String operation) {
        CompletableFutureCompleteUnderLockDetector detector =
                AsyncTestContext.currentCompletableFutureCompleteUnderLockDetector();
        return detector == null ? null : detector.completing(operation);
    }

    /**
     * A function registered on a {@code CompletableFuture}, carrying the registering thread's clock
     * and the completions it follows to whichever thread runs it, and that thread's clock back to a
     * join on the registering thread (#741).
     *
     * <p>The JDK runs a dependent stage's function on the thread that completes its source, on an
     * executor for the async forms, or inside the registering call when the source is already
     * complete, all in code the agent does not weave. The wrapper is never handed back: a
     * {@code CompletableFuture} keeps its functions to itself. It acquires what a woven
     * {@code complete} released to each source it waits for, and what the task behind a source
     * this thread submitted published when it finished. A stage that follows either of two sources
     * acquires neither, since it is not known which one it followed. Like {@link HandedTask} it
     * carries a task token, so a pool thread running a stage the body registered is attributed to
     * the run while it runs (#834).
     */
    abstract static class HandedStage extends Handed {

        private final HappensBefore.Stamp registered;
        private final long token;
        private final @Nullable AsyncTestContext registeredIn;

        /** As {@link HandedTask}'s: the run's lock-order validator, and the locks held at the registration (#2279). */
        private final @Nullable LockOrderValidator order;
        private final @Nullable CarriedLocks registeredUnder;

        /** What the thread was running before this function; used by that thread alone. */
        private @Nullable Object orderBefore;

        /**
         * The {@code CompletableFuture} a composing function returned, for {@code thenCompose} and
         * {@code exceptionallyCompose}: the stage completes when that one does (#741). An inner
         * {@code supplyAsync} task or stage completes its future in JDK code, with no woven {@code complete} to
         * release anything, so what is known of it is looked up by the thread that ran the function, which
         * remembers what it submitted. Used by that thread alone.
         */
        @Nullable Object composed;

        /** The executor that runs the function, when it is known, and the thread that is in the call which hands it that. */
        private @Nullable Executor runsOn;
        private @Nullable Thread handing;

        /**
         * Takes the registering thread's clock, on that thread.
         *
         * @param source the stage the function follows, {@code null} when that is not known
         * @param other  the second stage it also follows, {@code null} for none or not known
         */
        HandedStage(@Nullable Object source, @Nullable Object other) {
            this.registered = HappensBefore.handOff();
            follow(source, other);
            this.token = TOKENS.incrementAndGet();
            this.registeredIn = AsyncTestContext.agentContext();
            this.order = registeredIn == null ? null : registeredIn.lockOrderValidator;
            this.registeredUnder = order == null ? null : order.handingOver();
            TelemetryRegistry.taskSubmitted(token);
        }

        /**
         * Orders the thread about to run the function after everything it follows, and lends it
         * the registering thread's run (#834).
         *
         * @return what the thread was lent before, for {@link #end}
         */
        @SuppressWarnings("ReferenceEquality") // this very thread
        final @Nullable AsyncTestContext begin() {
            if (runsOn != null && handing != Thread.currentThread() // NOPMD CompareObjectsWithEquals - identity
                    && AgentConcurrencyUtilHooks.RUNNING_HANDED.get() == null) {
                Interrupts.worksIn(runsOn);
            }
            HappensBefore.receive(registered);
            FinishedFutures.observedAll(outcome.follows());
            follow(); // from here on the function makes the stage done, and a long chain keeps no stage before it
            AsyncTestContext lentBefore = AsyncTestContext.lend(registeredIn);
            orderBefore = LockOrderValidator.stageStarting(order, registeredUnder);
            TelemetryRegistry.taskStarted(token);
            // Inside the loan, so a callback a pool thread runs for the run is the run's.
            CompletableFutureBlockingCallbackDetector callbacks =
                    AsyncTestContext.currentCfBlockingCallbackDetector();
            if (callbacks != null) {
                callbacks.recordEnterCallback(FunctionNames.of(callback()), Thread.currentThread());
            }
            if (CompletableFutureCompleteUnderLockDetector.completesUnderLock()) { // it runs inside the complete (#2327)
                CompletableFutureCompleteUnderLockDetector.dependentStarts(FunctionNames.of(callback()), callback().getClass());
            }
            return lentBefore;
        }

        /**
         * {@return {@code executor}, or one in front of it that notes on whichever thread hands it this function that it
         * refused} That thread makes the stage fail, so whoever sees that comes after it, and with it after the shutdown the
         * function was refused for (#2294). A stage of a class of the program's own is given what its caller gave.
         *
         * @param follows  the stage that is asked for this one
         * @param executor what the caller gave, {@code null} for the JDK to refuse
         */
        final Executor through(CompletableFuture<Object> follows, Executor executor) {
            return follows.getClass().getClassLoader() == null && EndedPools.canRefuse(executor)
                    ? new StageExecutor(executor, this) : executor;
        }

        /** {@return the caller's function this stage runs} */
        abstract Object callback();

        /**
         * Takes the clock of the thread that ran the function, for a join of the stage, and ends
         * the loan {@link #begin} made.
         *
         * @param lentBefore what {@link #begin} returned
         */
        final void end(@Nullable AsyncTestContext lentBefore) {
            CompletableFutureCompleteUnderLockDetector.dependentEnds();
            CompletableFutureBlockingCallbackDetector callbacks =
                    AsyncTestContext.currentCfBlockingCallbackDetector();
            if (callbacks != null) {
                callbacks.recordExitCallback(Thread.currentThread());
            }
            AgentForkJoinHooks.endsInItsPool();
            if (outcome.finishedWith(HappensBefore.handOff()) && composed != null) {
                if (FinishedFutures.isWaitedForItself(composed)) {
                    follow(composed);
                } else {
                    outcome.follow(List.of(FinishedFutures.ofIfDone(composed)));
                }
            }
            TelemetryRegistry.taskEnded();
            LockOrderValidator.taskEnded(orderBefore);
            AsyncTestContext.restoreLent(lentBefore);
        }
    }

    /** What the JDK hands the function of one stage to; see {@link HandedStage#through}. */
    private record StageExecutor(Executor executor, HandedStage stage) implements Executor {

        @Override
        public void execute(Runnable function) {
            EndedPools.handing(executor);
            stage.runsOn = executor;
            stage.handing = Thread.currentThread();
            try {
                executor.execute(function);
            } catch (RejectedExecutionException refused) {
                EndedPools.refusedBy(executor, refused);
                stage.outcome.finishedWith(HappensBefore.handOff());
                throw refused;
            } finally {
                stage.handing = null; // NOPMD NullAssignment - the call is over
            }
        }
    }

    /** A {@link HandedStage} for every function shape but the two-argument function. */
    static final class StageFunction extends HandedStage
            implements Function<Object, Object>, Consumer<Object>, BiConsumer<Object, Object>, Runnable {

        private final Object function;

        /** Whether the stage waits for the future the function returns; a {@code thenApply} may return one too. */
        private boolean composing;

        StageFunction(Object function, @Nullable Object source, @Nullable Object other) {
            super(source, other);
            this.function = function;
        }

        @Override
        Object callback() {
            return function;
        }

        @Override
        @SuppressWarnings("unchecked") // the caller's own function, erased at the call site
        public @Nullable Object apply(@Nullable Object value) {
            AsyncTestContext lentBefore = begin();
            try {
                Object result = ((Function<@Nullable Object, @Nullable Object>) function).apply(value);
                if (composing && result instanceof CompletableFuture) {
                    composed = result;
                }
                return result;
            } finally {
                end(lentBefore);
            }
        }

        @Override
        @SuppressWarnings("unchecked") // the caller's own action, erased at the call site
        public void accept(@Nullable Object value) {
            AsyncTestContext lentBefore = begin();
            try {
                ((Consumer<@Nullable Object>) function).accept(value);
            } finally {
                end(lentBefore);
            }
        }

        @Override
        @SuppressWarnings("unchecked") // the caller's own action, erased at the call site
        public void accept(@Nullable Object value, @Nullable Object failure) {
            AsyncTestContext lentBefore = begin();
            try {
                ((BiConsumer<@Nullable Object, @Nullable Object>) function).accept(value, failure);
            } finally {
                end(lentBefore);
            }
        }

        @Override
        public void run() {
            AsyncTestContext lentBefore = begin();
            try {
                FutureTaskRuns.runAny((Runnable) function);
            } finally {
                end(lentBefore);
            }
        }

        /** {@return this function as {@code thenCompose} takes it} */
        @SuppressWarnings("unchecked") // apply returns what the caller's function returned
        Function<Object, CompletionStage<Object>> composing() {
            composing = true;
            return (Function<Object, CompletionStage<Object>>) (Function<?, ?>) this;
        }

        /** {@return this function as {@code exceptionally} takes it} */
        @SuppressWarnings("unchecked") // apply hands the failure to the caller's function unchanged
        Function<Throwable, Object> recovering() {
            return (Function<Throwable, Object>) (Function<?, ?>) this;
        }

        /** {@return this function as {@code exceptionallyCompose} takes it} */
        @SuppressWarnings("unchecked") // as composing and recovering together
        Function<Throwable, CompletionStage<Object>> recoveringBy() {
            composing = true;
            return (Function<Throwable, CompletionStage<Object>>) (Function<?, ?>) this;
        }

        /** The function's own, so a stage that prints its function prints the caller's. */
        @Override
        public String toString() {
            return function.toString();
        }
    }

    /** A {@link HandedStage} for a two-argument function, {@code thenCombine} and {@code handle}. */
    static final class StageBiFunction extends HandedStage implements BiFunction<Object, Object, Object> {

        private final Object function;

        StageBiFunction(Object function, @Nullable Object source, @Nullable Object other) {
            super(source, other);
            this.function = function;
        }

        @Override
        Object callback() {
            return function;
        }

        @Override
        @SuppressWarnings("unchecked") // the caller's own function, erased at the call site
        public @Nullable Object apply(@Nullable Object value, @Nullable Object second) {
            AsyncTestContext lentBefore = begin();
            try {
                return ((BiFunction<@Nullable Object, @Nullable Object, @Nullable Object>) function)
                        .apply(value, second);
            } finally {
                end(lentBefore);
            }
        }

        /** {@return this function as {@code handle} takes it} */
        @SuppressWarnings("unchecked") // apply hands the failure to the caller's function unchanged
        BiFunction<Object, Throwable, Object> handling() {
            return (BiFunction<Object, Throwable, Object>) (BiFunction<?, ?, ?>) this;
        }

        /** The function's own, so a stage that prints its function prints the caller's. */
        @Override
        public String toString() {
            return function.toString();
        }
    }

    /**
     * The futures this thread submitted most recently, each with its {@link HandedTask} or
     * {@link HandedStage}, so a
     * get on this thread can find what the task published (#741).
     *
     * <p>A future the JDK returns cannot carry the task's clock, and a map keyed by every future
     * would cost an entry per submission. What a get needs is almost always a future its own
     * thread submitted, so each thread keeps its last ones, up to {@link #MAX_KEPT}, and a get forgets the one it
     * found. Any other get, on another thread or of a future no longer kept, asks {@link FinishedFutures}.
     */
    static final class Submissions {

        /** How many submissions a thread starts out able to remember. */
        private static final int INITIAL_KEPT = 16;

        /**
         * The most a thread remembers. A thread that submits, then gets each future, then reads the
         * results is correct however many it submitted, and anything forgotten reports it (#1176). It
         * grows on demand, so a thread that submits a few tasks pays for sixteen slots as before.
         */
        static final int MAX_KEPT = 1024;

        private static final ThreadLocal<Submissions> MINE = ThreadLocal.withInitial(Submissions::new);

        private @Nullable Object[] futures = new Object[INITIAL_KEPT];
        private @Nullable Handed[] tasks = new Handed[INITIAL_KEPT];
        private int next;

        /** {@return {@code future}, remembered on this thread with the task behind it, which the thread has handed over} */
        static <F> F remember(F future, Handed task) {
            keep(future, task);
            if (task instanceof HandedTask handed) {
                handed.isBehind(future);
            }
            FinishedFutures.remember(future, task.outcome);
            return future;
        }

        /**
         * As {@link #remember}, for a future another thread is to take, out of a completion service: this one does not
         * hold it, nor the answer in it (#2290).
         */
        static <F> F rememberWeakly(F future, HandedTask task) {
            keep(new WeakReference<Object>(future), task);
            task.isBehind(future);
            FinishedFutures.remember(future, task.outcome);
            return future;
        }

        /**
         * Remembers {@code future}, or what a weak reference in its place refers to, on this thread with the task that
         * may be behind it, handed over or about to be.
         */
        static void keep(Object future, Handed task) {
            Submissions mine = MINE.get();
            if (mine.next == mine.futures.length && mine.futures.length < MAX_KEPT) {
                mine.futures = Arrays.copyOf(mine.futures, mine.futures.length * 2);
                mine.tasks = Arrays.copyOf(mine.tasks, mine.tasks.length * 2);
            }
            if (mine.next == mine.futures.length) {
                mine.next = 0; // full at its largest: the oldest goes
            }
            mine.futures[mine.next] = future;
            mine.tasks[mine.next] = task;
            mine.next++;
        }

        /** {@return whether {@code kept} is {@code future} itself, not an equal one, or a weak reference to it} */
        @SuppressWarnings({"ReferenceEquality", "unchecked"}) // only what rememberWeakly made is ever referred to
        private static boolean isFor(@Nullable Object kept, Object future) {
            return kept == future // NOPMD CompareObjectsWithEquals - identity
                    || (kept instanceof WeakReference<?> weakly && ((WeakReference<Object>) weakly).refersTo(future));
        }

        /** {@return the task behind {@code future}, forgotten, or {@code null} if not remembered} */
        static @Nullable Handed forget(Object future) {
            Submissions mine = MINE.get();
            for (int i = 0; i < mine.futures.length; i++) {
                if (isFor(mine.futures[i], future)) {
                    Handed task = mine.tasks[i];
                    mine.futures[i] = null;
                    mine.tasks[i] = null;
                    return task;
                }
            }
            return null;
        }

        /**
         * {@return the work behind {@code future}, still remembered, or {@code null}}: a stage
         * registered on it needs what the work published without taking it from a later join.
         */
        static @Nullable Handed peek(Object future) {
            Submissions mine = MINE.get();
            for (int i = 0; i < mine.futures.length; i++) {
                if (isFor(mine.futures[i], future)) {
                    return mine.tasks[i];
                }
            }
            return null;
        }
    }

    /**
     * A task a scheduler runs over and over (#2290). Each run works for the run that scheduled it, and comes after the
     * schedule and the run before it, whichever threads of the pool they get.
     *
     * <p>Its future is never done by a run that succeeds: a run that throws makes it done, the {@link #failing work}
     * whoever sees that comes after, or a cancel. The program's own cancel waits for no run. The pool's, once it is shut
     * down, comes after the last one.
     */
    static final class RepeatedTask implements Runnable {

        private final Runnable task;
        private final ScheduledExecutorService pool;
        /** The {@link #pool} for whoever keeps the future, which keeps no pool. */
        private final WeakReference<ExecutorService> stoppedBy;
        private final @Nullable AsyncTestContext submittedIn;
        private final @Nullable LockOrderValidator order;
        private final Handed failing = new FailingRun();

        /** As {@link #latchesOfThisRun}, for the run under way. */
        private final IdentityHashMap<CountDownLatch, Integer> counted = new IdentityHashMap<>(2); // NOPMD LooseCoupling - Error Prone wants an identity map called one

        /** What the next run comes after, and the token it goes by. The pool hands them from run to run. */
        private HappensBefore.Stamp before;
        private long token;

        RepeatedTask(Runnable task, ScheduledExecutorService pool) {
            this.task = task;
            this.pool = pool;
            this.stoppedBy = stops(pool);
            this.submittedIn = AsyncTestContext.agentContext();
            this.order = submittedIn == null ? null : submittedIn.lockOrderValidator;
            this.before = HappensBefore.taskSubmitted();
            this.token = Handed.TOKENS.incrementAndGet();
            TelemetryRegistry.taskSubmitted(token);
            failing.outcome.ranUntil(before, stoppedBy); // the pool may cancel it before the first run
        }

        /** {@return the caller's task} */
        Runnable task() {
            return task;
        }

        /** {@return the scheduler} */
        ScheduledExecutorService pool() {
            return pool;
        }

        /** {@return what is known of this task by its future} */
        FinishedFutures.Outcome outcome() {
            return failing.outcome;
        }

        /** {@return {@code future}, by which the calling thread, and any other, finds the run that failed} */
        <F> F isBehind(F future) {
            Submissions.keep(new WeakReference<Object>(future), failing); // which does not hold the task
            FinishedFutures.remember(future, failing.outcome);
            return future;
        }

        @Override
        public void run() {
            HappensBefore.Stamp outerLaunch = HappensBefore.taskStarting(before);
            AsyncTestContext lentBefore = AsyncTestContext.lend(submittedIn);
            Object orderBefore = LockOrderValidator.taskStarting(order, null); // nobody waits for it
            TelemetryRegistry.taskStarted(token);
            AgentConcurrencyUtilHooks.mdcAtTaskStart();
            AgentContextHooks.taskStarts(task, pool);
            long taskBefore = AgentConcurrencyUtilHooks.enterTask();
            RepeatedTask outer = RUNNING_REPEATED.get();
            RUNNING_REPEATED.set(this);
            boolean failed = true;
            try {
                FutureTaskRuns.runAny(task);
                failed = false;
            } finally {
                HappensBefore.release(EndedPools.endedInto(pool));
                before = HappensBefore.taskSubmitted();
                HappensBefore.Stamp ended = HappensBefore.taskEnding(outerLaunch);
                RUNNING_REPEATED.set(outer);
                counted.clear();
                if (failed) {
                    failing.outcome.finishedWith(ended);
                } else {
                    failing.outcome.ranUntil(ended, stoppedBy);
                    // While the thread still works for the run: the bridge takes a token from no other.
                    token = Handed.TOKENS.incrementAndGet();
                    TelemetryRegistry.taskSubmitted(token);
                }
                TelemetryRegistry.taskEnded();
                AgentConcurrencyUtilHooks.leaveTask(taskBefore);
                AgentConcurrencyUtilHooks.mdcAtTaskEnd();
                AgentContextHooks.taskEnds();
                LockOrderValidator.taskEnded(orderBefore);
                AsyncTestContext.restoreLent(lentBefore);
            }
        }

        @Override
        public String toString() {
            return task.toString();
        }
    }

    /** The periodic task whose run the calling thread is in. */
    private static final ThreadLocal<@Nullable RepeatedTask> RUNNING_REPEATED = new ThreadLocal<>();

    /** {@return the periodic task of a scheduler whose run the calling thread is in, {@code null} outside of one} */
    static @Nullable RepeatedTask runningRepeated() {
        return RUNNING_REPEATED.get();
    }

    /**
     * {@return the latches the calling thread's run of a periodic task, of a scheduler or a {@code Timer}, counted down so
     * far, and how often; {@code null} outside of such a run}
     */
    static @Nullable IdentityHashMap<CountDownLatch, Integer> latchesOfThisRun() { // NOPMD LooseCoupling - Error Prone wants an identity map called one
        RepeatedTask repeated = RUNNING_REPEATED.get();
        if (repeated != null) {
            return repeated.counted;
        }
        RunningTimerTask onATimer = RUNNING_TIMER_TASK.get();
        return onATimer != null && onATimer.scheduled().periodic // NOPMD ReturnEmptyCollectionRatherThanNull - null is no such run
                ? onATimer.counted() : null;
    }

    /** The run that ended a {@link RepeatedTask}, if one did. */
    private static final class FailingRun extends Handed {
    }

    // ---- java.util.Timer tasks (#1351) ------------------------------------------------------

    /**
     * A {@code TimerTask} a woven {@code Timer.schedule} or {@code scheduleAtFixedRate} handed over:
     * the scheduler's clock, its run, and the token the timer thread publishes around a run, so the
     * telemetry bridge attributes that thread to the run while it runs the task (#745, #1351).
     *
     * <p>The task itself cannot be wrapped as an executor's is: {@code cancel()},
     * {@code scheduledExecutionTime()} and the task's state live on the object the caller holds, and
     * a {@code Timer} refuses a task scheduled twice. So it is remembered by identity and the woven
     * {@code run()} of a {@code TimerTask} subclass asks for it.
     */
    static final class ScheduledTimerTask {
        final HappensBefore.Stamp submitted;
        final @Nullable AsyncTestContext submittedIn;
        /** The locks held at the schedule are not kept: this map would hold them, and nobody waits for a timer. */
        final @Nullable LockOrderValidator order;
        final boolean periodic;
        /** The token of the run to come; a periodic task gets a fresh one at the end of each run. */
        volatile long token;

        ScheduledTimerTask(boolean periodic) {
            this.submitted = HappensBefore.handOff();
            this.submittedIn = AsyncTestContext.agentContext();
            this.order = submittedIn == null ? null : submittedIn.lockOrderValidator;
            this.periodic = periodic;
            this.token = Handed.TOKENS.incrementAndGet();
        }
    }

    /**
     * The scheduled tasks, weakly: a task the timer has dropped (run once, cancelled, or its timer
     * gone) leaves with its last reference. By identity: a subclass may have a {@code hashCode} of its own.
     */
    private static final WeakInstances<ScheduledTimerTask> SCHEDULED_TIMER_TASKS = new WeakInstances<>();

    /** The scheduled task the calling timer thread is running, and the run it lent the thread. */
    private record RunningTimerTask(TimerTask task, ScheduledTimerTask scheduled,
                                    @Nullable AsyncTestContext lentBefore, @Nullable Object orderBefore,
                                    IdentityHashMap<CountDownLatch, Integer> counted) { // NOPMD LooseCoupling - Error Prone wants an identity map called one
    }

    private static final ThreadLocal<RunningTimerTask> RUNNING_TIMER_TASK = new ThreadLocal<>();

    /** The class of every {@code java.util.Timer}'s own thread, package-private in the JDK. */
    private static final String TIMER_THREAD = "java.util.TimerThread";

    /**
     * Records a task the calling thread hands to a {@code Timer}, before the timer can run it.
     * A task a timer already holds keeps its record: a second schedule throws, and must not change
     * the token of the run in progress.
     *
     * @param task     the task scheduled; {@code null} is ignored, the schedule throws for it
     * @param periodic whether the timer runs it again after each run
     */
    static void timerTaskScheduled(@Nullable TimerTask task, boolean periodic) {
        if (task == null || SCHEDULED_TIMER_TASKS.get(task) != null) {
            return;
        }
        ScheduledTimerTask scheduled = new ScheduledTimerTask(periodic);
        SCHEDULED_TIMER_TASKS.computeIfAbsent(task, () -> scheduled);
        TelemetryRegistry.taskSubmitted(scheduled.token);
    }

    /**
     * The start of a woven {@code TimerTask.run()}: on a timer thread, for a task a woven schedule
     * recorded, the thread receives the scheduler's clock, works for the scheduler's run, and is
     * attributed to it until {@link #timerTaskEnded}. Anywhere else, a direct call of {@code run()}
     * or a {@code super.run()} inside a run already begun, it does nothing.
     *
     * @param task the task whose {@code run()} began
     */
    static void timerTaskStarting(@Nullable TimerTask task) {
        if (task == null || RUNNING_TIMER_TASK.get() != null
                || !TIMER_THREAD.equals(Thread.currentThread().getClass().getName())) {
            return;
        }
        ScheduledTimerTask scheduled = SCHEDULED_TIMER_TASKS.get(task);
        if (scheduled == null) {
            return;
        }
        HappensBefore.receive(scheduled.submitted);
        RUNNING_TIMER_TASK.set(new RunningTimerTask(task, scheduled, AsyncTestContext.lend(scheduled.submittedIn),
                LockOrderValidator.taskStarting(scheduled.order, null), new IdentityHashMap<>(2)));
        TelemetryRegistry.taskStarted(scheduled.token);
    }

    /**
     * The normal end of a woven {@code TimerTask.run()}, which undoes {@link #timerTaskStarting}.
     * A periodic task publishes the token of its next run first, while the thread is still
     * attributed, since the bridge takes a token only from a thread working for the run. A run
     * that throws never gets here, and kills the timer thread with it.
     *
     * @param task the task whose {@code run()} returned
     */
    @SuppressWarnings("ReferenceEquality") // the task, by identity
    static void timerTaskEnded(@Nullable TimerTask task) {
        RunningTimerTask running = RUNNING_TIMER_TASK.get();
        if (running == null || running.task() != task) { // NOPMD CompareObjectsWithEquals - the task, by identity
            return;
        }
        RUNNING_TIMER_TASK.remove();
        ScheduledTimerTask scheduled = running.scheduled();
        if (scheduled.periodic) {
            scheduled.token = Handed.TOKENS.incrementAndGet();
            TelemetryRegistry.taskSubmitted(scheduled.token);
        }
        TelemetryRegistry.taskEnded();
        LockOrderValidator.taskEnded(running.orderBefore());
        AsyncTestContext.restoreLent(running.lentBefore());
    }
}
