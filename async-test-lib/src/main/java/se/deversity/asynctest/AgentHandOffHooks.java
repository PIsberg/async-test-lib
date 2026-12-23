package se.deversity.asynctest;

import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.TimerTask;
import java.util.WeakHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.CarriedLocks;
import se.deversity.asynctest.diagnostics.CompletableFutureBlockingCallbackDetector;
import se.deversity.asynctest.diagnostics.CompletableFutureCommonPoolBlockingDetector;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.LockOrderValidator;
import se.deversity.asynctest.diagnostics.MissedSignalDetector;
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
     * The futures an {@code allOf} waits for, and the work this thread knew to be behind each. It
     * completes only once they all have, so observing it observes every one of them. An
     * {@code anyOf} completes once one of them has, so observing it observes the ones that are
     * done when the observer looks: reading that a child is done is the read a join of it would
     * make, whichever child completed the {@code anyOf}. Taken when
     * {@code allOf} is called, because a thread remembers only its last {@link Submissions#MAX_KEPT}
     * submissions: a child submitted further back than that, like one this thread did not submit, is
     * observed only through what a woven {@code complete} released to it.
     */
    static final class HandedAll extends Handed {

        private final CompletableFuture<?>[] children;
        private final @Nullable Handed[] work;
        private final boolean onlyTheDone;

        HandedAll(CompletableFuture<?>[] children) {
            this(children, false);
        }

        /**
         * @param children    the futures waited for
         * @param onlyTheDone whether observing this observes only the children already done, as
         *                    for an {@code anyOf}
         */
        HandedAll(CompletableFuture<?>[] children, boolean onlyTheDone) {
            this.onlyTheDone = onlyTheDone;
            this.children = children.clone();
            this.work = new Handed[children.length];
            for (int i = 0; i < children.length; i++) {
                work[i] = Submissions.peek(children[i]);
            }
        }

        void observed() {
            for (int i = 0; i < children.length; i++) {
                if (!onlyTheDone || children[i].isDone()) {
                    AgentConcurrencyUtilHooks.observed(children[i], work[i]);
                }
            }
        }
    }

    /**
     * Work handed to another thread, or to a later moment, with the stamp of the thread that ran
     * it taken when it finished; {@code null} until then. The stamp is what a get or join on the
     * thread that handed it over receives (#741).
     */
    abstract static class Handed {

        /** Where task tokens come from; unique in the JVM, which is what the bridge matches on. */
        static final AtomicLong TOKENS = new AtomicLong();

        private volatile HappensBefore.@Nullable Stamp finished;

        /** Where a thread that did not hand this work over finds {@link #finished}, once its future is known. */
        private volatile @Nullable Outcome outcome;

        /** {@return the stamp the work finished with, {@code null} while it has not} */
        final HappensBefore.@Nullable Stamp finished() {
            return finished;
        }

        /**
         * Publishes the stamp the work finished with, before its future completes. When the future is done
         * already, a {@code cancel}, a timeout or a {@code complete} did that, and whoever sees it done knows
         * nothing of what this work did, unless the work itself did it: a woven {@code complete} released then, a
         * {@code cancel} did not.
         */
        final void finishedWith(HappensBefore.Stamp stamp) {
            Outcome known = outcome;
            if (known != null && known.isDone()) {
                return;
            }
            finished = stamp;
            known = outcome;
            if (known != null) {
                known.finished = stamp;
            }
        }

        /** Ties this work to the future its executor returned; the work may have finished already. */
        final void isBehind(Outcome made) {
            outcome = made;
            HappensBefore.Stamp done = finished; // written before outcome is read there, so one of the two sees the other
            if (done != null) {
                made.finished = done;
            }
        }
    }

    /**
     * How the work behind one future finished, for a thread other than the one that handed it over
     * (#2278). Holds neither the work nor, strongly, the future, so it keeps nothing of the user's.
     */
    static final class Outcome extends WeakReference<Object> {

        volatile HappensBefore.@Nullable Stamp finished;

        Outcome(Object future) {
            super(future);
        }

        boolean isDone() {
            return says(get(), Future::isDone);
        }

        /** {@return whether {@code future} was cancelled, which its work did not do and may not know of yet} */
        static boolean isCancelled(Object future) {
            return says(future, Future::isCancelled);
        }

        /**
         * Asks a future of the user's. A minimal stage, {@code completedStage} and what is derived from one, is a
         * {@code Future} that refuses both questions, and a subclass may do anything: that says no.
         */
        private static boolean says(@Nullable Object future, Predicate<Future<?>> question) {
            try {
                return future instanceof Future<?> asked && question.test(asked);
            } catch (RuntimeException refused) { // NOPMD AvoidCatchingGenericException - the user's code goes on
                return false;
            }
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

        final Object task;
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
            this.task = task;
            this.submitted = HappensBefore.taskSubmitted();
            this.token = TOKENS.incrementAndGet();
            this.submittedIn = AsyncTestContext.agentContext();
            this.order = submittedIn == null ? null : submittedIn.lockOrderValidator;
            this.submittedUnder = order == null ? null : order.handingOver();
            // Only a worker's own submission can be one the interrupt injection follows (#2077): a
            // thread the run merely took on (#2253) must not switch its rounds to tasks.
            this.submittedBy = submittedIn == null || !AsyncTestContext.isWorkerOf(submittedIn)
                    ? null : Thread.currentThread();
            this.adoption = ControlledSchedule.submitting();
            this.perturbed = Perturbation.submitting();
            TelemetryRegistry.taskSubmitted(token);
            AgentContextHooks.handOff(this);
        }

        /** {@return this task, remembering the executor it is submitted to} */
        HandedTask onExecutor(Object submittedTo) {
            executor = submittedTo;
            pool = submittedTo;
            return this;
        }

        /** {@return this task, remembering the pool it ends in, for termination only (#1266)} */
        HandedTask endsIn(Object executedBy) {
            pool = executedBy;
            return this;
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
                pool.recordCommonPoolSubmission(this, Thread.currentThread(), AgentConcurrencyUtilHooks.callbackLabel(task));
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
            long taskBefore = AgentConcurrencyUtilHooks.enterTask();
            HandedTask outer = AgentConcurrencyUtilHooks.COMMON_POOL_TASK.get();
            boolean entered = enterPool();
            HandedTask outerRunning = AgentConcurrencyUtilHooks.RUNNING_HANDED.get();
            AgentConcurrencyUtilHooks.RUNNING_HANDED.set(this);
            Object window = null;
            boolean nestedPass = false;
            Object sameGate = null;
            if (drainGate != null) {
                Object reArmed = AgentConcurrencyUtilHooks.reArmedGate();
                nestedPass = outerRunning != null || reArmed != null;
                Object outerGate = outerRunning != null ? outerRunning.drainGate : reArmed;
                sameGate = drainGate.equals(outerGate) ? drainGate : null; // a gate's token equals by identity
                window = MissedSignalDetector.agentPassStarting(nestedPass);
            }
            try {
                ((Runnable) task).run();
            } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - marked and rethrown as is
                // If it kills this pool thread, the death is the submitting run's (#1253).
                BodyThreadFailures.handedTaskThrew(submittedIn, thrown);
                throw thrown;
            } finally {
                AgentConcurrencyUtilHooks.RUNNING_HANDED.set(outerRunning);
                if (drainGate != null) {
                    // a drain pass's take window ends with it, unless an outer pass of this gate goes on (#2148)
                    MissedSignalDetector.agentPassEnded(window, nestedPass, sameGate);
                }
                leavePool(entered, outer);
                HappensBefore.release(pool);
                finishedWith(HappensBefore.taskEnding(outerLaunch));
                TelemetryRegistry.taskEnded();
                AgentConcurrencyUtilHooks.leaveTask(taskBefore);
                AgentConcurrencyUtilHooks.mdcAtTaskEnd();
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
            long taskBefore = AgentConcurrencyUtilHooks.enterTask();
            HandedTask outer = AgentConcurrencyUtilHooks.COMMON_POOL_TASK.get();
            boolean entered = enterPool();
            HandedTask outerRunning = AgentConcurrencyUtilHooks.RUNNING_HANDED.get();
            AgentConcurrencyUtilHooks.RUNNING_HANDED.set(this);
            Consumer<@Nullable Throwable> interrupts = AsyncTestContext.taskStarting(submittedIn, submittedBy);
            Throwable failed = null;
            try {
                return ((Callable<?>) task).call();
            } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - noted for the interrupt judgement and rethrown
                failed = thrown;
                throw thrown;
            } finally {
                if (interrupts != null) {
                    judged(interrupts, failed); // first, while the flag is as the task left it (#2077)
                }
                AgentConcurrencyUtilHooks.RUNNING_HANDED.set(outerRunning);
                leavePool(entered, outer);
                HappensBefore.release(pool);
                finishedWith(HappensBefore.taskEnding(outerLaunch));
                TelemetryRegistry.taskEnded();
                AgentConcurrencyUtilHooks.leaveTask(taskBefore);
                AgentConcurrencyUtilHooks.mdcAtTaskEnd();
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
            long taskBefore = AgentConcurrencyUtilHooks.enterTask();
            HandedTask outer = AgentConcurrencyUtilHooks.COMMON_POOL_TASK.get();
            boolean entered = enterPool();
            HandedTask outerRunning = AgentConcurrencyUtilHooks.RUNNING_HANDED.get();
            AgentConcurrencyUtilHooks.RUNNING_HANDED.set(this);
            Consumer<@Nullable Throwable> interrupts = AsyncTestContext.taskStarting(submittedIn, submittedBy);
            Throwable failed = null;
            try {
                return ((Supplier<?>) task).get();
            } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - noted for the interrupt judgement and rethrown
                failed = thrown;
                throw thrown;
            } finally {
                if (interrupts != null) {
                    judged(interrupts, failed); // first, while the flag is as the task left it (#2077)
                }
                AgentConcurrencyUtilHooks.RUNNING_HANDED.set(outerRunning);
                leavePool(entered, outer);
                HappensBefore.release(pool);
                finishedWith(HappensBefore.taskEnding(outerLaunch));
                TelemetryRegistry.taskEnded();
                AgentConcurrencyUtilHooks.leaveTask(taskBefore);
                AgentConcurrencyUtilHooks.mdcAtTaskEnd();
                LockOrderValidator.taskEnded(orderBefore);
                AsyncTestContext.restoreLent(lentBefore);
                ControlledSchedule.taskEnded(scheduled);
                Perturbation.taskEnded(paused);
            }
        }

        /** The task's own, so a future that prints its task prints the caller's. */
        @Override
        public String toString() {
            return task.toString();
        }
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
        private final @Nullable Object source;
        private final @Nullable Object other;
        private final @Nullable Handed sourceWork;
        private final @Nullable Handed otherWork;
        private final long token;
        private final @Nullable AsyncTestContext registeredIn;

        /** As {@link HandedTask}'s: the run's lock-order validator, and the locks held at the registration (#2279). */
        private final @Nullable LockOrderValidator order;
        private final @Nullable CarriedLocks registeredUnder;

        /** What the thread was running before this function; used by that thread alone. */
        private @Nullable Object orderBefore;

        /**
         * The {@code CompletableFuture} the function returned, for {@code thenCompose} and
         * {@code exceptionallyCompose}: the stage completes when that one does (#741).
         */
        volatile @Nullable Object composed;

        /**
         * The work behind {@link #composed}, when the function's thread submitted or registered
         * it: an inner {@code supplyAsync} task or stage completes its future in JDK code, with
         * no woven {@code complete} to release anything, so what it did reaches a later observer
         * only through this. {@link Submissions} is per thread, so it is looked up on the thread
         * that ran the function, and written before {@link #composed}.
         */
        volatile @Nullable Handed composedWork;

        /**
         * Orders the calling thread after the stage {@code work}'s function returned, when it is
         * a composing stage: the stage completed when that inner one did.
         */
        static void followComposed(@Nullable Handed work) {
            if (work instanceof HandedStage stage) {
                Object inner = stage.composed;
                if (inner != null) {
                    AgentConcurrencyUtilHooks.observed(inner, stage.composedWork);
                }
            }
        }

        /**
         * Takes the registering thread's clock, on that thread.
         *
         * @param source the stage the function follows, {@code null} when that is not known
         * @param other  the second stage it also follows, {@code null} for none or not known
         */
        HandedStage(@Nullable Object source, @Nullable Object other) {
            this.registered = HappensBefore.handOff();
            this.source = source;
            this.other = other;
            this.sourceWork = source == null ? null : Submissions.peek(source);
            this.otherWork = other == null ? null : Submissions.peek(other);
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
        final @Nullable AsyncTestContext begin() {
            HappensBefore.receive(registered);
            if (source != null) {
                HappensBefore.acquire(source);
            }
            if (other != null) {
                HappensBefore.acquire(other);
            }
            if (sourceWork instanceof HandedAll all) {
                all.observed();
            } else if (sourceWork != null) {
                HappensBefore.receive(sourceWork.finished());
            } else if (source != null) {
                HappensBefore.receive(Submissions.finishedElsewhere(source));
            }
            followComposed(sourceWork);
            if (otherWork instanceof HandedAll all) {
                all.observed();
            } else if (otherWork != null) {
                HappensBefore.receive(otherWork.finished());
            } else if (other != null) {
                HappensBefore.receive(Submissions.finishedElsewhere(other));
            }
            followComposed(otherWork);
            AsyncTestContext lentBefore = AsyncTestContext.lend(registeredIn);
            orderBefore = LockOrderValidator.stageStarting(order, registeredUnder);
            TelemetryRegistry.taskStarted(token);
            // Inside the loan, so a callback a pool thread runs for the run is the run's.
            CompletableFutureBlockingCallbackDetector callbacks =
                    AsyncTestContext.currentCfBlockingCallbackDetector();
            if (callbacks != null) {
                callbacks.recordEnterCallback(AgentConcurrencyUtilHooks.callbackLabel(callback()), Thread.currentThread());
            }
            return lentBefore;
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
            CompletableFutureBlockingCallbackDetector callbacks =
                    AsyncTestContext.currentCfBlockingCallbackDetector();
            if (callbacks != null) {
                callbacks.recordExitCallback(Thread.currentThread());
            }
            finishedWith(HappensBefore.handOff());
            TelemetryRegistry.taskEnded();
            LockOrderValidator.taskEnded(orderBefore);
            AsyncTestContext.restoreLent(lentBefore);
        }
    }

    /** A {@link HandedStage} for every function shape but the two-argument function. */
    static final class StageFunction extends HandedStage
            implements Function<Object, Object>, Consumer<Object>, BiConsumer<Object, Object>, Runnable {

        private final Object function;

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
                if (result instanceof CompletableFuture) {
                    composedWork = Submissions.peek(result);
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
                ((Runnable) function).run();
            } finally {
                end(lentBefore);
            }
        }

        /** {@return this function as {@code thenCompose} takes it} */
        @SuppressWarnings("unchecked") // apply returns what the caller's function returned
        Function<Object, CompletionStage<Object>> composing() {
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
     * found. Any other get, on another thread or of a future no longer kept, asks
     * {@link #finishedElsewhere}, which knows only the end of the work: what an {@code allOf} waited
     * for, and the stage a composing function returned, are found on the submitting thread alone.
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

        /**
         * The futures of every thread, each in the one slot its identity hash names: a table of a fixed
         * size, so a submission costs one small object and no map entry. A later future in the same slot
         * replaces the earlier one, whose get on another thread then orders nothing (#2278).
         */
        private static final AtomicReferenceArray<Outcome> SHARED = new AtomicReferenceArray<>(4096);

        private static int slotOf(Object future) {
            return System.identityHashCode(future) & (SHARED.length() - 1);
        }

        /**
         * {@return the stamp the work behind {@code future} finished with, whichever thread handed it over,
         * or {@code null} when it has not finished or is not known}
         */
        static HappensBefore.@Nullable Stamp finishedElsewhere(Object future) {
            Outcome outcome = SHARED.get(slotOf(future));
            return outcome != null && outcome.refersTo(future) ? outcome.finished : null;
        }

        private @Nullable Object[] futures = new Object[INITIAL_KEPT];
        private @Nullable Handed[] tasks = new Handed[INITIAL_KEPT];
        private int next;

        /** {@return {@code future}, remembered on this thread with the task behind it} */
        static <F> F remember(F future, Handed task) {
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
            if (!(task instanceof HandedAll)) {
                Outcome outcome = new Outcome(future);
                task.isBehind(outcome);
                SHARED.set(slotOf(future), outcome);
            }
            return future;
        }

        /** {@return the task behind {@code future}, forgotten, or {@code null} if not remembered} */
        @SuppressWarnings("ReferenceEquality") // the same future, not an equal one
        static @Nullable Handed forget(Object future) {
            Submissions mine = MINE.get();
            for (int i = 0; i < mine.futures.length; i++) {
                if (mine.futures[i] == future) { // NOPMD CompareObjectsWithEquals - identity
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
        @SuppressWarnings("ReferenceEquality") // the same future, not an equal one
        static @Nullable Handed peek(Object future) {
            Submissions mine = MINE.get();
            for (int i = 0; i < mine.futures.length; i++) {
                if (mine.futures[i] == future) { // NOPMD CompareObjectsWithEquals - identity
                    return mine.tasks[i];
                }
            }
            return null;
        }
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
     * gone) leaves with its last reference. {@code TimerTask} keeps {@code Object}'s identity
     * equality unless a subclass overrides it.
     */
    private static final Map<TimerTask, ScheduledTimerTask> SCHEDULED_TIMER_TASKS =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** The scheduled task the calling timer thread is running, and the run it lent the thread. */
    private record RunningTimerTask(TimerTask task, @Nullable AsyncTestContext lentBefore, @Nullable Object orderBefore) {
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
        if (task == null || SCHEDULED_TIMER_TASKS.containsKey(task)) {
            return;
        }
        ScheduledTimerTask scheduled = new ScheduledTimerTask(periodic);
        SCHEDULED_TIMER_TASKS.putIfAbsent(task, scheduled);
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
        RUNNING_TIMER_TASK.set(new RunningTimerTask(task, AsyncTestContext.lend(scheduled.submittedIn),
                LockOrderValidator.taskStarting(scheduled.order, null)));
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
        ScheduledTimerTask scheduled = SCHEDULED_TIMER_TASKS.get(task);
        if (scheduled != null && scheduled.periodic) {
            scheduled.token = Handed.TOKENS.incrementAndGet();
            TelemetryRegistry.taskSubmitted(scheduled.token);
        }
        TelemetryRegistry.taskEnded();
        LockOrderValidator.taskEnded(running.orderBefore());
        AsyncTestContext.restoreLent(running.lentBefore());
    }
}
