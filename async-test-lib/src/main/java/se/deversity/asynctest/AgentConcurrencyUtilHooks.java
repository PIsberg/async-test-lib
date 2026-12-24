package se.deversity.asynctest;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.Cleaner;
import java.lang.reflect.UndeclaredThrowableException;
import java.nio.charset.Charset;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collector;
import java.util.function.Predicate;
import java.util.function.IntFunction;
import java.util.function.BinaryOperator;
import java.util.Optional;
import java.util.Comparator;
import java.util.Spliterator;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.stream.DoubleStream;
import java.util.stream.LongStream;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.function.IntToLongFunction;
import java.util.function.IntToDoubleFunction;
import java.util.function.LongToIntFunction;
import java.util.function.LongToDoubleFunction;
import java.util.function.DoubleToIntFunction;
import java.util.function.DoubleToLongFunction;
import java.util.stream.BaseStream;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.OptionalDouble;
import java.util.IntSummaryStatistics;
import java.util.LongSummaryStatistics;
import java.util.DoubleSummaryStatistics;
import java.util.function.IntUnaryOperator;
import java.util.function.IntPredicate;
import java.util.function.IntSupplier;
import java.util.function.IntBinaryOperator;
import java.util.function.ObjIntConsumer;
import java.util.function.ToIntFunction;
import java.util.function.LongUnaryOperator;
import java.util.function.LongPredicate;
import java.util.function.LongFunction;
import java.util.function.LongBinaryOperator;
import java.util.function.ObjLongConsumer;
import java.util.function.ToLongFunction;
import java.util.function.DoubleUnaryOperator;
import java.util.function.DoublePredicate;
import java.util.function.DoubleFunction;
import java.util.function.DoubleBinaryOperator;
import java.util.function.ObjDoubleConsumer;
import java.util.function.ToDoubleFunction;
import java.util.function.DoubleConsumer;
import java.util.function.LongConsumer;
import java.util.function.IntConsumer;
import java.util.Set;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.BlockingQueue;
import java.util.PrimitiveIterator;
import java.util.Iterator;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionService;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Phaser;
import java.util.concurrent.locks.ReentrantLock;
import java.lang.reflect.Field;
import java.util.concurrent.Exchanger;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.AlienCallUnderLockDetector;
import se.deversity.asynctest.diagnostics.BlockingCleanerActionDetector;
import se.deversity.asynctest.diagnostics.CarriedLocks;
import se.deversity.asynctest.diagnostics.CompletableFutureObtrudeDetector;
import se.deversity.asynctest.diagnostics.MissedSignalDetector;
import se.deversity.asynctest.diagnostics.ThreadPoolMonitor;
import se.deversity.asynctest.diagnostics.ABAProblemDetector;
import se.deversity.asynctest.diagnostics.BlockingQueueDetector;
import se.deversity.asynctest.diagnostics.CompletableFutureBlockingCallbackDetector;
import se.deversity.asynctest.diagnostics.CompletableFutureCommonPoolBlockingDetector;
import se.deversity.asynctest.diagnostics.CompletableFutureCompletionLeakDetector;
import se.deversity.asynctest.diagnostics.CompletableFutureExceptionDetector;
import se.deversity.asynctest.diagnostics.CountDownLatchDetector;
import se.deversity.asynctest.diagnostics.ExecutorShutdownDetector;
import se.deversity.asynctest.diagnostics.FutureIgnoredDetector;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.LatchMisuseDetector;
import se.deversity.asynctest.diagnostics.LockOrderValidator;
import se.deversity.asynctest.diagnostics.BlockingOnNonBlockingThreadDetector;
import se.deversity.asynctest.diagnostics.AtomicNonAtomicUpdateDetector;
import se.deversity.asynctest.diagnostics.DiscardedTaskFutureDetector;
import se.deversity.asynctest.diagnostics.ExecutorDeadlockDetector;
import se.deversity.asynctest.diagnostics.MdcContextLeakDetector;
import se.deversity.asynctest.diagnostics.ProcessStreamStarvationDetector;
import se.deversity.asynctest.diagnostics.ThreadLocalMonitor;
import se.deversity.asynctest.diagnostics.SemaphoreMisuseDetector;
import se.deversity.asynctest.diagnostics.UnreachableMaxPoolSizeDetector;
import se.deversity.asynctest.diagnostics.WeakInstances;
import se.deversity.asynctest.telemetry.TelemetryRegistry;
import se.deversity.asynctest.telemetry.ControlledSchedule;
import se.deversity.vibetags.annotations.AIContract;
import se.deversity.asynctest.AgentHandOffHooks.Handed;
import se.deversity.asynctest.AgentHandOffHooks.HandedAll;
import se.deversity.asynctest.AgentHandOffHooks.HandedStage;
import se.deversity.asynctest.AgentHandOffHooks.HandedTask;
import se.deversity.asynctest.AgentHandOffHooks.RepeatedTask;
import se.deversity.asynctest.AgentHandOffHooks.StageBiFunction;
import se.deversity.asynctest.AgentHandOffHooks.StageFunction;
import se.deversity.asynctest.AgentHandOffHooks.Submissions;
import se.deversity.asynctest.FinishedFutures.Completion;

/**
 * Hooks for the {@code java.util.concurrent} coordination primitives.
 *
 * <h2>Why these need the agent</h2>
 *
 * <p>A {@link Semaphore} whose permits leak, a {@link CountDownLatch} counted down the wrong number
 * of times, a {@link BlockingQueue} whose {@code offer} silently returned {@code false}: each is a
 * bug the library has had a detector for throughout, and each detector could only see it if the
 * test author called a {@code record} method by hand. These are not types a test author thinks to
 * instrument - they are plumbing, used deep inside the class under test.
 *
 * <h2>Why sharing is not the question here</h2>
 *
 * <p>Unlike the shared-instance family, sharing is the whole point of these objects: a latch nobody
 * shares does nothing. What the detectors report is misuse of the protocol, so the hooks record the
 * operation and its outcome rather than the instance alone. That is also why the return values
 * matter: the boolean an {@code offer} discards is the entire finding.
 *
 * <h2>Ordering</h2>
 *
 * <p>Acquisition and release follow the rule {@link AgentLockHooks} sets - record after acquiring
 * and before releasing, so the recorded interval is contained by the real one. A call that throws
 * records nothing, because nothing happened.
 *
 * <p>The same rule feeds {@link HappensBefore}: a {@code release} and a {@code countDown} release
 * the primitive before the call, an acquire that took a permit and an {@code await} that reached
 * zero acquire it after, which are the edges the {@code java.util.concurrent} memory consistency
 * effects name. The queue hand-offs reach the model through the ownership events. The
 * {@code CompletableFuture}, {@code Future}, {@code ExecutorService} and {@code Exchanger} hooks
 * exist for the model alone (#741), and follow the same rule: release before the call, withdraw
 * a release the call refused, acquire after a call that returned.
 *
 * @since 1.10.0
 */
@AIContract(reason = "Called from bytecode the agent rewrites: method names and erased signatures here are matched by CollectionAccessWeaver.CONCURRENCY_ENTRIES and cannot change independently of it. Every hook must perform the original operation and propagate its exceptions unchanged, InterruptedException included - these types throw it as a matter of course and swallowing one would change the interruption semantics of the code under test. Record after acquiring and before releasing, the containment rule AgentLockHooks documents, and record nothing when the underlying call throws, except that a submit or execute the executor refuses records the RejectedExecutionException with ThreadPoolMonitor before rethrowing that same exception (#1055), and that execute, a Runnable submit and an immediate schedule gate a work-in-progress drain before the call, since a task the executor runs inline drains before the call returns, and withdraw that gate when the call throws (#1950, #2105), while a delayed schedule, a Callable submit or schedule, a periodic schedule, runAsync, supplyAsync, the *Async stage forms, invokeAll and invokeAny only answer the add before them (invokeAll and invokeAny also when they throw after accepting their tasks: an ExecutionException, TimeoutException or InterruptedException; an invokeAll of no tasks, or a timed one on AbstractExecutorService's own invokeAll whose timeout had elapsed, accepted none and answers nothing), opening, judging and withdrawing no gate, set aside during the call and answered once it returned, and a delayed schedule the scheduler accepted re-arming a gate's own drain defers that gate's judgement by its delay (#2105 review), as does one made from inside a pass of that drain whose task is declared in the drain's class, taken or not, for at most 2 s past the gate's last take or add from 0; the pass knows its gate from the HandedTask an execute or Runnable submit makes (the gate it opened, else the one the running pass hands on), and on the JDK's own ScheduledThreadPoolExecutor, directly or behind Executors wrappers, a one-shot schedule runs its task as a HandedTask too, which neither getQueue nor shutdownNow hands out, and an immediate schedule and a re-arm carry the gate in it to the pass they start (#2148, #2290). A *Async stage form returns a stage the JDK already failed when its executor refused the task; a stage failed by a RejectedExecutionException leaves the add as a throw does (#2154). offer, poll and the timed await must record their actual return value: the boolean a caller discards is the whole bug these detectors report. The observe* call must stay ahead of the operation: it is where LatchMisuseDetector and BlockingQueueDetector learn a subject exists at all, and the latch's starting count is only readable before this call decrements it. offerResultDiscarded is not an operation: the weaver substitutes it for the POP that follows an offer whose boolean the caller never read, so it is always the instruction after one of the offer hooks on the same thread, and it must stay that way - the detector correlates it to the offer recorded immediately before, and that correlation is exact only because the weaver emits it in place of the POP and nowhere else. awaitResultTested is its mirror for a timed CountDownLatch.await: the weaver emits it in front of the IFNE that tests the result and falls into the caller's code for a false, it returns the boolean it took, and it withdraws only the timeout the await just recorded on the same thread, because a caller that branches on the timeout handles it (#1501).")
public final class AgentConcurrencyUtilHooks {

    private AgentConcurrencyUtilHooks() {
    }

    /**
     * {@return the calling thread's {@link ABAProblemDetector} view of {@code atomic}, or
     * {@code null} when no test with that detector runs on this thread} (#817)
     *
     * <p>Not a substitution: the {@code AtomicReference} hooks in {@link TelemetryRegistry} ask it
     * before each woven operation, and run the operation through the answer when there is one.
     *
     * @param atomic the atomic a woven call site invoked
     * @since 1.12.3
     */
    public static ABAProblemDetector.@Nullable AgentSlot abaSlot(Object atomic) {
        ControlledSchedule.point();
        ABAProblemDetector detector = AsyncTestContext.currentABAProblemDetector();
        return detector == null ? null : detector.agentSlot(atomic);
    }

    /**
     * {@return the calling thread's {@link ABAProblemDetector} view of the reference field
     * {@code selector} reaches inside {@code holder}, or {@code null} when no test with that
     * detector runs on this thread} (#817)
     *
     * <p>For the {@code AtomicReferenceFieldUpdater} and {@code VarHandle} hooks in
     * {@link TelemetryRegistry}, which perform their operation under the view's monitor.
     *
     * @param holder   the object whose field is the slot
     * @param selector the updater or handle the call site invoked
     * @since 1.12.4
     */
    public static ABAProblemDetector.@Nullable AgentSlot abaSlot(Object holder, Object selector) {
        ControlledSchedule.point();
        ABAProblemDetector detector = AsyncTestContext.currentABAProblemDetector();
        return detector == null ? null : detector.agentSlot(holder, selector);
    }

    /**
     * {@return the calling thread's {@link ABAProblemDetector} view of element {@code index} of
     * {@code array}, or {@code null} when no test with that detector runs on this thread} (#817)
     *
     * @param array the {@code AtomicReferenceArray}, or the array a {@code VarHandle} reaches
     * @param index the element's index
     * @since 1.12.4
     */
    public static ABAProblemDetector.@Nullable AgentSlot abaSlot(Object array, int index) {
        ControlledSchedule.point();
        ABAProblemDetector detector = AsyncTestContext.currentABAProblemDetector();
        return detector == null ? null : detector.agentSlot(array, index);
    }

    /**
     * Weaves {@code Semaphore.acquire()}.
     *
     * @param receiver the semaphore
     * @throws InterruptedException if interrupted while waiting
     */
    public static void acquire(Semaphore receiver) throws InterruptedException {
        ControlledSchedule.point();
        receiver.acquire();
        recordAcquired(receiver, 1);
    }

    /**
     * Weaves {@code Semaphore.acquireUninterruptibly()} (#1501): the same acquisition as
     * {@link #acquire(Semaphore)}. Unwoven, the release that returned the permit was recorded with
     * no acquisition before it, an over-release on a thread that had acquired before, and the
     * acquire edge was missing.
     *
     * @param receiver the semaphore
     */
    public static void acquireUninterruptibly(Semaphore receiver) {
        ControlledSchedule.point();
        receiver.acquireUninterruptibly();
        recordAcquired(receiver, 1);
    }

    /**
     * Weaves {@code Semaphore.acquireUninterruptibly(int)}, its permits recorded as
     * {@link #acquire(Semaphore, int)} records it (#1501).
     *
     * @param receiver the semaphore
     * @param permits  how many permits to take
     */
    public static void acquireUninterruptibly(Semaphore receiver, int permits) {
        ControlledSchedule.point();
        receiver.acquireUninterruptibly(permits);
        recordAcquired(receiver, permits);
    }

    /**
     * Weaves {@code Semaphore.drainPermits()} (#1501). The drained permits are held by the
     * draining thread, so a release that returns them is no over-release; they are not counted as
     * acquisitions, so a pool drained to close it and never refilled is no leak.
     *
     * @param receiver the semaphore
     * @return how many permits were taken
     */
    public static int drainPermits(Semaphore receiver) {
        ControlledSchedule.point();
        int drained = receiver.drainPermits();
        if (drained > 0) {
            HappensBefore.acquire(receiver);
            SemaphoreMisuseDetector detector = AsyncTestContext.currentSemaphoreMisuseDetector();
            if (detector != null) {
                detector.recordDrain(receiver, receiver.getClass().getName(), drained);
            } else {
                detector = AsyncTestContext.helperSemaphoreMisuseDetector();
                if (detector != null) {
                    detector.recordHelperAcquire(receiver, receiver.getClass().getName(), drained);
                }
            }
        }
        return drained;
    }

    /**
     * Weaves {@code Semaphore.tryAcquire()}.
     *
     * @param receiver the semaphore
     * @return whether a permit was taken
     */
    public static boolean tryAcquire(Semaphore receiver) {
        ControlledSchedule.point();
        boolean acquired = receiver.tryAcquire();
        if (acquired) {
            recordAcquired(receiver, 1);
        }
        return acquired;
    }

    /**
     * The tasks a woven {@link #futureTaskRun} is inside right now. A get on another thread can
     * return between the task completing and the run returning, and waits out that window in
     * {@link #awaitDirectRun} so that it acquires what the run released (#1307).
     */
    private static final Set<Object> RUNNING_DIRECTLY = ConcurrentHashMap.newKeySet();

    /**
     * Whether any {@code FutureTask} was ever run through {@link #futureTaskRun}. Every executor
     * future is a {@code FutureTask} too, and until this is set a get on one looks nothing up.
     */
    private static volatile boolean futureTaskRunDirectly;

    /** How long a get waits for a direct run it observed complete to return and release. */
    private static final long DIRECT_RUN_RETURN_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    /**
     * Weaves {@code FutureTask.run()} called by the code under test, the Memoizer idiom, where
     * no executor wraps the task: when the run ends, what the callable did is released to the
     * task, and a woven get that observed the completion acquires it (#1307).
     *
     * @param receiver the task the caller runs on its own thread
     */
    public static void futureTaskRun(FutureTask<Object> receiver) {
        ControlledSchedule.point();
        futureTaskRunDirectly = true;
        RUNNING_DIRECTLY.add(receiver);
        try {
            // This row takes a FutureTask-typed run() from the Runnable.run row, a call being
            // substituted once, so a FutureTask subclass is judged as a callback here too (#2184);
            // a JDK FutureTask is left out there, since it hides whose task it runs.
            AgentIoHooks.callbackRun(receiver);
        } finally {
            if (!FinishedFutures.isCancelled(receiver)) { // its reader hears the cancel, not a run that went on (#2288)
                HappensBefore.release(receiver);
            }
            RUNNING_DIRECTLY.remove(receiver);
        }
    }

    /**
     * Waits, briefly, for a direct run of {@code task} that has completed it to release: the
     * runner is between the task's completion and the end of {@link #futureTaskRun}, with no
     * scheduling point in between. Bounded, so a task that gets itself costs a pause, not a hang.
     */
    private static void awaitDirectRun(Object task) {
        spinWhile(STILL_RUNNING_DIRECTLY, task, task);
    }

    /**
     * The tasks a thread waited for in vain, since the one that ran them had more to do after they were done. The
     * next one who asks, a loop that polls say, does not wait again.
     */
    private static final WeakInstances<Boolean> WAITED_FOR = new WeakInstances<>();

    /** Whether a direct run of a task is still inside {@link #futureTaskRun}; a constant, so no call allocates. */
    private static final Predicate<Object> STILL_RUNNING_DIRECTLY = RUNNING_DIRECTLY::contains;

    /** Whether a thread has not ended yet; a constant, so no call allocates. */
    private static final Predicate<Thread> STILL_ALIVE = Thread::isAlive;

    /**
     * Spins while {@code going} holds for {@code subject}, for at most
     * {@link #DIRECT_RUN_RETURN_NANOS}: the wait between {@code task} completing and the run that
     * completed it handing over (#1307, #1350). Bounded, so a task that gets itself costs a pause,
     * not a hang, and a task somebody waited for in vain costs no more.
     */
    private static <T> void spinWhile(Predicate<T> going, T subject, Object task) {
        if (!going.test(subject) || WAITED_FOR.get(task) != null) {
            return;
        }
        long deadline = System.nanoTime() + DIRECT_RUN_RETURN_NANOS;
        while (going.test(subject)) {
            if (System.nanoTime() - deadline >= 0) {
                WAITED_FOR.computeIfAbsent(task, () -> true);
                return;
            }
            Thread.onSpinWait();
        }
    }

    /**
     * Joins the thread a woven class constructed around {@code task}, once it has ended (#1350).
     *
     * <p>A get that observed the task complete returns while that thread may still be leaving
     * {@code FutureTask.run} and {@code Thread.run}, where nothing of the task's runs any more, so
     * waiting for its end is waiting for nothing the task did. Bounded like
     * {@link #awaitDirectRun}: a thread still alive after it is not joined, since
     * {@link HappensBefore#join} orders nothing for a live thread.
     */
    private static void joinThreadThatRan(Object task) {
        Thread runner = AgentThreadHooks.runnerOf(task);
        if (runner == null) {
            return;
        }
        spinWhile(STILL_ALIVE, runner, task);
        HappensBefore.join(runner);
    }

    /**
     * Weaves {@code Semaphore.release()}.
     *
     * @param receiver the semaphore
     */
    public static void release(Semaphore receiver) {
        ControlledSchedule.point();
        recordReleasing(receiver, 1);
        HappensBefore.release(receiver);
        receiver.release();
    }

    /**
     * Weaves {@code Semaphore.acquire(int)}.
     *
     * <p>The permit-count overloads matter more than they look. The detector's finding is a
     * balance - acquisitions against releases - so a semaphore used as {@code acquire(3)} then
     * {@code release(1)} leaks two permits, and recording one event for each call would have made
     * that read as balanced. Each permit is therefore recorded separately, which is what keeps
     * the arithmetic meaning what it says. None of these overloads was woven at all before
     * (#434), so a pool sized in permits was invisible.
     *
     * @param receiver the semaphore
     * @param permits  how many permits to take
     * @throws InterruptedException if interrupted while waiting
     */
    public static void acquire(Semaphore receiver, int permits) throws InterruptedException {
        ControlledSchedule.point();
        receiver.acquire(permits);
        recordAcquired(receiver, permits);
    }

    /**
     * Weaves {@code Semaphore.tryAcquire(int)}.
     *
     * @param receiver the semaphore
     * @param permits  how many permits to take
     * @return whether they were taken
     */
    public static boolean tryAcquire(Semaphore receiver, int permits) {
        ControlledSchedule.point();
        boolean acquired = receiver.tryAcquire(permits);
        if (acquired) {
            recordAcquired(receiver, permits);
        }
        return acquired;
    }

    /**
     * Weaves {@code Semaphore.tryAcquire(long, TimeUnit)}, the timed form.
     *
     * @param receiver the semaphore
     * @param timeout  how long to wait
     * @param unit     the unit of {@code timeout}
     * @return whether a permit was taken
     * @throws InterruptedException if interrupted while waiting
     */
    public static boolean tryAcquire(Semaphore receiver, long timeout, TimeUnit unit)
            throws InterruptedException {
        ControlledSchedule.point();
        boolean acquired = receiver.tryAcquire(timeout, unit);
        if (acquired) {
            recordAcquired(receiver, 1);
        }
        return acquired;
    }

    /**
     * Weaves {@code Semaphore.tryAcquire(int, long, TimeUnit)}.
     *
     * @param receiver the semaphore
     * @param permits  how many permits to take
     * @param timeout  how long to wait
     * @param unit     the unit of {@code timeout}
     * @return whether they were taken
     * @throws InterruptedException if interrupted while waiting
     */
    public static boolean tryAcquire(Semaphore receiver, int permits, long timeout, TimeUnit unit)
            throws InterruptedException {
        ControlledSchedule.point();
        boolean acquired = receiver.tryAcquire(permits, timeout, unit);
        if (acquired) {
            recordAcquired(receiver, permits);
        }
        return acquired;
    }

    /**
     * Weaves {@code Semaphore.release(int)}.
     *
     * @param receiver the semaphore
     * @param permits  how many permits to return
     */
    public static void release(Semaphore receiver, int permits) {
        ControlledSchedule.point();
        recordReleasing(receiver, permits);
        HappensBefore.release(receiver);
        receiver.release(permits);
    }

    /**
     * Records permits taken. On a worker they are the run's own; on a thread that only works
     * for the run, a pool thread with a handed task or a thread the body started, they go to
     * the helper count, which is never a finding by itself.
     */
    private static void recordAcquired(Semaphore receiver, int permits) {
        HappensBefore.acquire(receiver);
        SemaphoreMisuseDetector detector = AsyncTestContext.currentSemaphoreMisuseDetector();
        if (detector != null) {
            detector.recordAcquire(receiver, receiver.getClass().getName(), permits);
            return;
        }
        detector = AsyncTestContext.helperSemaphoreMisuseDetector();
        if (detector != null) {
            detector.recordHelperAcquire(receiver, receiver.getClass().getName(), permits);
        }
    }

    /**
     * Records permits about to be returned, the way {@link #recordAcquired} records them taken.
     * A release on a helper thread used to be dropped, so a worker waiting on a signal that a
     * pool task or a started thread sent was reported as leaking the permit it took.
     */
    private static void recordReleasing(Semaphore receiver, int permits) {
        SemaphoreMisuseDetector detector = AsyncTestContext.currentSemaphoreMisuseDetector();
        if (detector != null) {
            detector.recordRelease(receiver, receiver.getClass().getName(), permits);
            return;
        }
        detector = AsyncTestContext.helperSemaphoreMisuseDetector();
        if (detector != null) {
            detector.recordHelperRelease(receiver, receiver.getClass().getName(), permits);
        }
    }

    /**
     * Weaves {@code CountDownLatch.countDown()}.
     *
     * <p>The latch is observed before it is counted down, which is what lets
     * {@code LatchMisuseDetector} recover the count it started from. Observing afterwards would
     * read a count this very call has already decremented.
     *
     * @param receiver the latch
     */
    public static void countDown(CountDownLatch receiver) {
        ControlledSchedule.point();
        LatchMisuseDetector misuse = AsyncTestContext.currentLatchMisuseDetector();
        if (misuse != null) {
            misuse.observeLatch(receiver);
        }
        if (receiver.getClass() != CountDownLatch.class || receiver.getCount() > 0) { // else it does nothing
            HappensBefore.release(receiver);
        }
        receiver.countDown();
        CountDownLatchDetector counts = AsyncTestContext.currentCountDownLatchDetector();
        if (counts != null) {
            counts.recordCountDown(receiver);
        }
        if (misuse != null) {
            misuse.recordCountDown(receiver);
        }
    }

    /**
     * Weaves {@code CountDownLatch.getCount()}: a zero is what a returned {@link #await(CountDownLatch)} found
     * too, so whoever reads it comes after every countdown. Any other count orders nothing.
     *
     * @param receiver the latch
     * @return its count
     * @since 1.17.0
     */
    public static long getCount(CountDownLatch receiver) {
        ControlledSchedule.point();
        long count = receiver.getCount();
        if (count == 0) {
            HappensBefore.acquire(receiver);
        }
        return count;
    }

    /**
     * Weaves {@code CountDownLatch.await()}.
     *
     * @param receiver the latch
     * @throws InterruptedException if interrupted while waiting
     */
    public static void await(CountDownLatch receiver) throws InterruptedException {
        ControlledSchedule.point();
        if (receiver.getCount() > 0) {
            blocking("CountDownLatch.await", false);
        }
        LatchMisuseDetector misuse = AsyncTestContext.currentLatchMisuseDetector();
        // A thread the run handed work to may outlive it, so its await counts once it is back.
        boolean helper = misuse != null && AsyncTestContext.notAWorker();
        if (misuse != null) {
            misuse.observeLatch(receiver);
            if (!helper) {
                misuse.recordAwait(receiver);
            }
        }
        receiver.await();
        HappensBefore.acquire(receiver);
        // Reached only at zero, which is what tells LatchMisuseDetector that countdowns it never
        // saw happened in unwoven code rather than not at all (#499).
        if (misuse != null) {
            if (helper) {
                misuse.recordAwait(receiver);
            }
            misuse.recordAwaitReturned(receiver);
        }
        CountDownLatchDetector counts = AsyncTestContext.currentCountDownLatchDetector();
        if (counts != null) {
            counts.recordAwaitSuccess(receiver);
        }
    }

    /**
     * The latch the calling thread's last timed await timed out on, held weakly until
     * {@link #awaitResultTested} says the caller branched on the timeout (#1501).
     */
    private static final ThreadLocal<java.lang.ref.WeakReference<CountDownLatch>> TIMED_OUT_LATCH =
            new ThreadLocal<>();

    /**
     * Not an operation: the weaver calls it in front of an {@code IFNE} that tests the boolean a
     * timed {@code CountDownLatch.await} just returned and falls into the caller's code for a
     * {@code false}, which is the caller handling the timeout:
     * {@code while (!stop.await(1, MILLISECONDS))} or {@code if (!latch.await(...))} (#1501).
     * {@code if (latch.await(...)) { work }} jumps with an {@code IFEQ} instead, dropping the work
     * on a timeout, and keeps its finding. It is always the instruction after {@link #await(CountDownLatch, long, TimeUnit)} on
     * the same thread. A timeout that call recorded is withdrawn, since a stop-latch poll that is
     * never stopped runs exactly that way. A result that is discarded, stored, returned or passed
     * on keeps the timeout: Guava's {@code awaitUninterruptibly} returns it to a caller this hook
     * never sees.
     *
     * @param reachedZero what the await returned, which the jump after this call tests
     * @return {@code reachedZero}, for the jump
     * @since 1.15.0
     */
    public static boolean awaitResultTested(boolean reachedZero) {
        java.lang.ref.WeakReference<CountDownLatch> pending = TIMED_OUT_LATCH.get();
        if (pending == null) {
            return reachedZero;
        }
        TIMED_OUT_LATCH.remove();
        CountDownLatch latch = pending.get();
        if (reachedZero || latch == null) {
            return reachedZero;
        }
        LatchMisuseDetector misuse = AsyncTestContext.currentLatchMisuseDetector();
        if (misuse != null) {
            misuse.recordTimedAwaitHandled(latch);
        }
        CountDownLatchDetector counts = AsyncTestContext.currentCountDownLatchDetector();
        if (counts != null) {
            counts.recordTimeoutHandled(latch);
        }
        return false;
    }

    /**
     * Weaves {@code CountDownLatch.await(long, TimeUnit)}.
     *
     * <p>The timeout branch is the finding: a latch that timed out was not counted down as often as
     * somebody expected, and the boolean saying so is routinely discarded. A caller that branches
     * on it at once handles it, and {@link #awaitResultTested} withdraws the timeout then (#1501).
     *
     * @param receiver the latch
     * @param timeout  how long to wait
     * @param unit     the unit of {@code timeout}
     * @return whether the latch reached zero before the timeout
     * @throws InterruptedException if interrupted while waiting
     */
    public static boolean await(CountDownLatch receiver, long timeout, TimeUnit unit)
            throws InterruptedException {
        ControlledSchedule.point();
        LatchMisuseDetector misuse = AsyncTestContext.currentLatchMisuseDetector();
        // As in await(): a helper thread's await is recorded once it has come back (#1339).
        boolean helper = misuse != null && AsyncTestContext.notAWorker();
        if (misuse != null) {
            misuse.observeLatch(receiver);
            if (!helper) {
                misuse.recordAwait(receiver);
            }
        }
        boolean reachedZero = receiver.await(timeout, unit);
        if (reachedZero) {
            HappensBefore.acquire(receiver);
        }
        if (misuse != null && helper) {
            misuse.recordAwait(receiver);
        }
        // Only the true branch: a timed-out await proves nothing about the latch reaching zero.
        if (misuse != null && reachedZero) {
            misuse.recordAwaitReturned(receiver);
        }
        CountDownLatchDetector counts = AsyncTestContext.currentCountDownLatchDetector();
        if (counts != null) {
            if (reachedZero) {
                counts.recordAwaitSuccess(receiver);
            } else {
                counts.recordTimeout(receiver);
            }
        }
        if (reachedZero) {
            TIMED_OUT_LATCH.remove();
        } else {
            TIMED_OUT_LATCH.set(new java.lang.ref.WeakReference<>(receiver));
        }
        return reachedZero;
    }

    /**
     * {@code CyclicBarrier}'s private {@code generation} field, or {@code null} until it has been
     * opened for reading, which needs {@code java.util.concurrent} open to this library. The agent
     * opens it under collection weaving, the mode that weaves the barrier hooks, before the first
     * woven class runs (#1246). Set before {@link #barrierLockField}, so a non-null lock field
     * means this one is set too.
     */
    private static volatile @Nullable Field barrierGenerationField;

    /** {@code CyclicBarrier}'s private {@code lock} field, or {@code null} until it is readable. */
    private static volatile @Nullable Field barrierLockField;

    /** {@return the barrier's lock field, opened for reading now if it can be, or {@code null}} */
    private static @Nullable Field resolveBarrierFields() {
        try {
            Field lock = CyclicBarrier.class.getDeclaredField("lock");
            Field generation = CyclicBarrier.class.getDeclaredField("generation");
            if (lock.getType() != ReentrantLock.class
                    || !lock.trySetAccessible() || !generation.trySetAccessible()) {
                return null;
            }
            barrierGenerationField = generation;
            barrierLockField = lock;
            return lock;
        } catch (ReflectiveOperationException | RuntimeException e) { // NOPMD - a closed package is judged by the plain call
            return null;
        }
    }

    /**
     * Weaves {@code CyclicBarrier.await()} (#1246).
     *
     * <p>The memory model orders every action a party takes before {@code await} before every
     * action any party takes after a normal return from the same generation. The edge is keyed by
     * the barrier's own generation object, read under the barrier's own lock, and the arrival is
     * made inside the same hold: {@code await} takes that lock reentrantly, so no other party can
     * trip the barrier between the read and the arrival, and every release into a generation comes
     * from a party that arrived in it. A party already arriving for the next generation therefore
     * cannot publish into the one a slower party is just returning from. The party that trips the
     * barrier runs the barrier action inside its {@code await}, and the memory model orders every
     * party's actions before {@code await} before the action, and the action before every return
     * (#1267). So the tripping party, seen under the lock as the last to arrive, acquires the
     * generation before its {@code await}, and once that returns 0 it releases again before
     * giving up the lock, which no other party can return without.
     * A broken barrier, a
     * timeout, an interrupt or a {@code reset} returns abnormally, and acquires nothing; the release
     * is withdrawn. Where the fields cannot be read the call is made unchanged and orders nothing.
     *
     * @param receiver the barrier
     * @return the arrival index {@code await} returned
     * @throws InterruptedException   if interrupted while waiting
     * @throws BrokenBarrierException if the barrier broke
     */
    public static int await(CyclicBarrier receiver) throws InterruptedException, BrokenBarrierException {
        ControlledSchedule.point();
        blocking("CyclicBarrier.await", false);
        ReentrantLock lock = barrierLock(receiver);
        if (lock == null) {
            return receiver.await();
        }
        Object generation;
        int index;
        lock.lock();
        try {
            generation = barrierGeneration(receiver);
            HappensBefore.release(generation);
            if (trips(receiver)) {
                // Every other party released into this generation under the lock (#1267).
                HappensBefore.acquire(generation);
            }
            try {
                index = receiver.await();
            } catch (InterruptedException | BrokenBarrierException | RuntimeException | Error e) {
                HappensBefore.retract(generation);
                throw e;
            }
            if (index == 0) {
                // The tripping party ran the barrier action after its release above (#1267).
                HappensBefore.release(generation);
            }
        } finally {
            lock.unlock();
        }
        HappensBefore.acquire(generation);
        return index;
    }

    /**
     * Weaves {@code CyclicBarrier.await(long, TimeUnit)}, the same edge as {@link #await(CyclicBarrier)}.
     *
     * @param receiver the barrier
     * @param timeout  how long to wait
     * @param unit     the unit of {@code timeout}
     * @return the arrival index {@code await} returned
     * @throws InterruptedException   if interrupted while waiting
     * @throws BrokenBarrierException if the barrier broke
     * @throws TimeoutException       if the timeout elapsed, which breaks the barrier
     */
    public static int await(CyclicBarrier receiver, long timeout, TimeUnit unit)
            throws InterruptedException, BrokenBarrierException, TimeoutException {
        ControlledSchedule.point();
        blocking("CyclicBarrier.await", false);
        ReentrantLock lock = barrierLock(receiver);
        if (lock == null) {
            return receiver.await(timeout, unit);
        }
        Object generation;
        int index;
        lock.lock();
        try {
            generation = barrierGeneration(receiver);
            HappensBefore.release(generation);
            if (trips(receiver)) {
                // Every other party released into this generation under the lock (#1267).
                HappensBefore.acquire(generation);
            }
            try {
                index = receiver.await(timeout, unit);
            } catch (InterruptedException | BrokenBarrierException | TimeoutException
                     | RuntimeException | Error e) {
                HappensBefore.retract(generation);
                throw e;
            }
            if (index == 0) {
                // The tripping party ran the barrier action after its release above (#1267).
                HappensBefore.release(generation);
            }
        } finally {
            lock.unlock();
        }
        HappensBefore.acquire(generation);
        return index;
    }

    /**
     * {@return whether the calling party, holding the barrier's lock, is the one whose
     * {@code await} trips it and runs its action} Every other party is waiting, the barrier is not
     * broken, and nothing will make this {@code await} throw before it trips: an interrupted
     * thread's would.
     */
    private static boolean trips(CyclicBarrier barrier) {
        return !barrier.isBroken() && !Thread.currentThread().isInterrupted()
                && barrier.getNumberWaiting() == barrier.getParties() - 1;
    }

    /** {@return the barrier's lock, or {@code null} when it cannot be read} */
    private static @Nullable ReentrantLock barrierLock(CyclicBarrier barrier) {
        Field field = barrierLockField;
        if (field == null) {
            field = resolveBarrierFields();
            if (field == null) {
                return null;
            }
        }
        try {
            return (ReentrantLock) field.get(barrier);
        } catch (ReflectiveOperationException | RuntimeException e) { // NOPMD - unreadable orders nothing
            return null;
        }
    }

    /** {@return the generation the barrier is in, read under its lock, or {@code null}} */
    private static @Nullable Object barrierGeneration(CyclicBarrier barrier) {
        Field field = barrierGenerationField;
        if (field == null) {
            return null;
        }
        try {
            return field.get(barrier);
        } catch (ReflectiveOperationException | RuntimeException e) { // NOPMD - unreadable orders nothing
            return null;
        }
    }

    /**
     * Per root phaser, the object {@link HappensBefore} keys each recent phase by (#1265). Weak
     * on the phaser, so a phaser that is collected takes its tokens with it.
     */
    private static final Map<Phaser, PhaseTokens> PHASE_TOKENS =
            Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * A token for each of a phaser's last four phases. A registered party cannot be more than one
     * phase behind the phaser, since the phase never advances without its arrival, so four is
     * room to spare; an unregistered waiter that falls further behind finds no token and orders
     * nothing, which keeps a finding rather than hiding one.
     */
    private static final class PhaseTokens {
        static final int KEPT = 4;

        private final int[] phases = new int[KEPT];
        private final @Nullable Object[] tokens = new Object[KEPT];

        /** {@return the token of {@code phase}, made now if there is none} */
        synchronized Object token(int phase) {
            int slot = phase & 3;
            Object token = tokens[slot];
            if (token == null || phases[slot] != phase) {
                token = new Object();
                phases[slot] = phase;
                tokens[slot] = token;
            }
            return token;
        }

        /** {@return the token of {@code phase}, or {@code null} when nobody released into it} */
        synchronized @Nullable Object existing(int phase) {
            int slot = phase & 3;
            return phases[slot] == phase ? tokens[slot] : null;
        }
    }

    /**
     * {@return the token of the phase {@code phaser} is in now, or {@code null} once it has
     * terminated} Keyed by the root, whose phase every child of a tiered phaser shares.
     */
    private static @Nullable Object currentPhaseToken(Phaser phaser, int phase) {
        if (phase < 0) {
            return null;
        }
        return PHASE_TOKENS.computeIfAbsent(phaser.getRoot(), root -> new PhaseTokens()).token(phase);
    }

    /** {@return the token of {@code phase} of {@code phaser}'s root, or {@code null}} */
    private static @Nullable Object pastPhaseToken(Phaser phaser, int phase) {
        PhaseTokens tokens = PHASE_TOKENS.get(phaser.getRoot());
        return tokens == null ? null : tokens.existing(phase);
    }

    /**
     * Weaves {@code Phaser.arriveAndAwaitAdvance()} (#1265).
     *
     * <p>The {@code Phaser} javadoc orders every arrival in a phase before every return from
     * waiting for that phase to advance. This party releases into the phase it is in before it
     * arrives, and acquires that phase once the call returns the next one. The phase is read
     * before the call, which is exact for a registered party: the phase cannot advance without
     * its arrival. Where the returned phase says otherwise, an arrival the phaser did not need,
     * the release is withdrawn. A phaser forced to terminate mid-phase waits for nobody and orders
     * nothing; one that terminates as the phase completes still orders that phase (#1499).
     *
     * <p>A tiered phaser is keyed by its root: children advance when the root does, with the
     * root's phase numbers, so arrivals on two children of one root order each other.
     *
     * @param receiver the phaser
     * @return the phase the call returned: the next phase, or a negative one once terminated
     */
    public static int arriveAndAwaitAdvance(Phaser receiver) {
        ControlledSchedule.point();
        int phase = receiver.getPhase();
        Object token = currentPhaseToken(receiver, phase);
        HappensBefore.release(token);
        int next;
        try {
            next = receiver.arriveAndAwaitAdvance();
        } catch (RuntimeException | Error e) {
            HappensBefore.retract(token);
            throw e;
        }
        // A phaser that terminates as a phase completes, its last party deregistering or onAdvance
        // returning true, returns the next phase with the termination bit set to a waiting party:
        // the phase did complete, so its arrivals still order. Only a termination forced in the
        // middle of the phase leaves the phase unchanged, and orders nothing (#1499).
        int unmasked = next & Integer.MAX_VALUE;
        if (phase < 0 || (next < 0 && unmasked == phase)) {
            HappensBefore.retract(token);
            return next;
        }
        int arrived = (unmasked - 1) & Integer.MAX_VALUE;
        if (arrived != phase) {
            HappensBefore.retract(token);
        }
        HappensBefore.acquire(pastPhaseToken(receiver, arrived));
        return next;
    }

    /**
     * Weaves {@code Phaser.arrive()}: a release into the phase it arrives in, as in
     * {@link #arriveAndAwaitAdvance}, with nothing to acquire, since it does not wait (#1265).
     *
     * @param receiver the phaser
     * @return the arrival phase, or a negative phase once terminated
     */
    public static int arrive(Phaser receiver) {
        ControlledSchedule.point();
        int phase = receiver.getPhase();
        Object token = currentPhaseToken(receiver, phase);
        HappensBefore.release(token);
        int arrived;
        try {
            arrived = receiver.arrive();
        } catch (RuntimeException | Error e) {
            HappensBefore.retract(token);
            throw e;
        }
        if (arrived != phase) {
            HappensBefore.retract(token);
        }
        return arrived;
    }

    /**
     * Weaves {@code Phaser.arriveAndDeregister()}: the same release as {@link #arrive}; the
     * party's last arrival still counts toward the phase it arrives in (#1265).
     *
     * @param receiver the phaser
     * @return the arrival phase, or a negative phase once terminated
     */
    public static int arriveAndDeregister(Phaser receiver) {
        ControlledSchedule.point();
        int phase = receiver.getPhase();
        Object token = currentPhaseToken(receiver, phase);
        HappensBefore.release(token);
        int arrived;
        try {
            arrived = receiver.arriveAndDeregister();
        } catch (RuntimeException | Error e) {
            HappensBefore.retract(token);
            throw e;
        }
        if (arrived != phase) {
            HappensBefore.retract(token);
        }
        return arrived;
    }

    /**
     * Weaves {@code Phaser.awaitAdvance(int)} (#1265): once the phaser is past {@code phase},
     * every arrival in it happened, so the caller acquires it. A return of {@code phase} itself
     * cannot happen for a live phaser, and a negative one means it terminated; neither orders
     * anything. A phase the phaser has not reached yet returns at once and has no token.
     *
     * @param receiver the phaser
     * @param phase    the phase to wait out
     * @return the phase the call returned
     */
    public static int awaitAdvance(Phaser receiver, int phase) {
        ControlledSchedule.point();
        int next = receiver.awaitAdvance(phase);
        acquireAdvanced(receiver, phase, next);
        return next;
    }

    /**
     * Weaves {@code Phaser.awaitAdvanceInterruptibly(int)}, the same edge as
     * {@link #awaitAdvance(Phaser, int)} on a normal return.
     *
     * @param receiver the phaser
     * @param phase    the phase to wait out
     * @return the phase the call returned
     * @throws InterruptedException if interrupted while waiting
     */
    public static int awaitAdvanceInterruptibly(Phaser receiver, int phase)
            throws InterruptedException {
        ControlledSchedule.point();
        int next = receiver.awaitAdvanceInterruptibly(phase);
        acquireAdvanced(receiver, phase, next);
        return next;
    }

    /**
     * Weaves {@code Phaser.awaitAdvanceInterruptibly(int, long, TimeUnit)}, the same edge as
     * {@link #awaitAdvance(Phaser, int)} on a normal return.
     *
     * @param receiver the phaser
     * @param phase    the phase to wait out
     * @param timeout  how long to wait
     * @param unit     the unit of {@code timeout}
     * @return the phase the call returned
     * @throws InterruptedException if interrupted while waiting
     * @throws TimeoutException     if the timeout elapsed first
     */
    public static int awaitAdvanceInterruptibly(Phaser receiver, int phase, long timeout,
                                                TimeUnit unit)
            throws InterruptedException, TimeoutException {
        ControlledSchedule.point();
        int next = receiver.awaitAdvanceInterruptibly(phase, timeout, unit);
        acquireAdvanced(receiver, phase, next);
        return next;
    }

    /**
     * Acquires {@code phase} when the call that waited it out returned a later phase, with the
     * termination bit set or not: a phaser that terminates as a phase completes returns the next
     * phase terminated, and that phase's arrivals all happened. A termination forced mid-phase
     * returns the phase itself, terminated, and orders nothing (#1499).
     */
    private static void acquireAdvanced(Phaser receiver, int phase, int returned) {
        if (phase >= 0 && (returned & Integer.MAX_VALUE) != phase) {
            HappensBefore.acquire(pastPhaseToken(receiver, phase));
        }
    }

    /**
     * Weaves {@code Phaser.getPhase()}: whoever reads a phase comes after the arrivals of those before it, as
     * after an {@link #awaitAdvance(Phaser, int)} of each.
     *
     * @param receiver the phaser
     * @return its phase, negative once it terminated
     * @since 1.17.0
     */
    public static int getPhase(Phaser receiver) {
        ControlledSchedule.point();
        int phase = receiver.getPhase();
        acquireBefore(receiver, phase);
        return phase;
    }

    /**
     * Weaves {@code Phaser.isTerminated()}: a {@code true} comes after the arrivals of every phase that
     * completed. One forced in the middle of a phase says nothing of that phase (#1499).
     *
     * @param receiver the phaser
     * @return whether it terminated
     * @since 1.17.0
     */
    public static boolean isTerminated(Phaser receiver) {
        ControlledSchedule.point();
        boolean terminated = receiver.isTerminated();
        if (terminated) {
            acquireBefore(receiver, receiver.getPhase());
        }
        return terminated;
    }

    /** Acquires each phase before {@code phase}, the termination bit aside, that still has its token. */
    private static void acquireBefore(Phaser receiver, int phase) {
        int reached = phase & Integer.MAX_VALUE;
        for (int past = Math.max(0, reached - PhaseTokens.KEPT + 1); past < reached; past++) {
            HappensBefore.acquire(pastPhaseToken(receiver, past));
        }
    }

    /**
     * Weaves {@code BlockingQueue.offer(Object)}.
     *
     * <p>The discarded boolean is the bug: an {@code offer} that returned {@code false} dropped the
     * element, and the caller usually never looks.
     *
     * @param receiver the queue
     * @param element  the element to add
     * @return whether the element was added
     */
    public static boolean offer(BlockingQueue<Object> receiver, Object element) {
        ControlledSchedule.point();
        AgentDeadlineHooks.written(receiver, false, "offer"); // as Queue.offer's hook does (#2186)
        BlockingQueueDetector detector = AsyncTestContext.currentBlockingQueueDetector();
        if (detector != null) {
            detector.observeQueue(receiver);
        }
        // Before the offer, so the take that removes the element drains after it (#630).
        TelemetryRegistry.ownershipOffered(element, receiver);
        AgentCollectionHooks.elementAdding(receiver, element); // a queue held as a map's value (#2102)
        HandedTask again = requeued(receiver, element); // by a pool's own execute (#2229)
        boolean added = false;
        try {
            added = receiver.offer(again == null ? element : again);
        } finally {
            if (!added) { // refused, or the call threw: nothing was handed over (#742, #1418)
                TelemetryRegistry.ownershipRefused(element, receiver);
                if (again != null) {
                    again.abandoned();
                }
            }
        }
        if (detector != null) {
            detector.recordOffer(receiver, receiver.getClass().getName(), added);
        }
        return added;
    }

    /**
     * Weaves {@code BlockingQueue.offer(Object, long, TimeUnit)}, the timed form.
     *
     * <p>The timed overloads are the ones production code reaches for - an untimed {@code offer}
     * that returns immediately and an untimed {@code poll} that returns {@code null} are the
     * shapes people avoid - and neither was woven (#434). The discarded boolean is the same bug
     * either way.
     *
     * @param receiver the queue
     * @param element  the element to add
     * @param timeout  how long to wait for space
     * @param unit     the unit of {@code timeout}
     * @return whether the element was added
     * @throws InterruptedException if interrupted while waiting
     */
    public static boolean offer(BlockingQueue<Object> receiver, Object element, long timeout,
                                TimeUnit unit) throws InterruptedException {
        ControlledSchedule.point();
        AgentDeadlineHooks.written(receiver, false, "offer");
        BlockingQueueDetector detector = AsyncTestContext.currentBlockingQueueDetector();
        if (detector != null) {
            detector.observeQueue(receiver);
        }
        TelemetryRegistry.ownershipOffered(element, receiver);
        AgentCollectionHooks.elementAdding(receiver, element); // a queue held as a map's value (#2102)
        HandedTask again = requeued(receiver, element); // by a pool's own execute (#2229)
        boolean added = false;
        try {
            added = receiver.offer(again == null ? element : again, timeout, unit);
        } finally {
            if (!added) { // refused, or the call threw: nothing was handed over (#742)
                TelemetryRegistry.ownershipRefused(element, receiver);
                if (again != null) {
                    again.abandoned();
                }
            }
        }
        if (detector != null) {
            detector.recordOffer(receiver, receiver.getClass().getName(), added);
        }
        return added;
    }

    /**
     * Weaves the {@code POP} that follows a {@code BlockingQueue.offer} whose result the caller
     * never read.
     *
     * <p>Not an operation of its own. The offer already happened and was recorded by
     * {@link #offer(BlockingQueue, Object)} or its timed form, on this thread, as the instruction
     * before this one: the weaver substitutes this call for the {@code POP} and for nothing else,
     * so adjacency is guaranteed by construction rather than assumed. What this adds is the one
     * fact the return value cannot carry - nobody looked. A {@code false} that was branched on is
     * backpressure working; a {@code false} that was popped is an element dropped on the floor,
     * and the detector counts only the second as a finding (#454).
     *
     * @param added what the offer returned, which is the value the caller discarded
     * @since 1.11.1
     */
    public static void offerResultDiscarded(boolean added) {
        BlockingQueueDetector detector = AsyncTestContext.currentBlockingQueueDetector();
        if (detector != null) {
            detector.recordOfferResultDiscarded(added);
        }
    }

    /**
     * Weaves {@code BlockingQueue.poll(long, TimeUnit)}, the timed form.
     *
     * @param receiver the queue
     * @param timeout  how long to wait for an element
     * @param unit     the unit of {@code timeout}
     * @return the head of the queue, or {@code null} on timeout
     * @throws InterruptedException if interrupted while waiting
     */
    public static Object poll(BlockingQueue<Object> receiver, long timeout, TimeUnit unit)
            throws InterruptedException {
        ControlledSchedule.point();
        AgentDeadlineHooks.written(receiver, false, "poll");
        BlockingQueueDetector detector = AsyncTestContext.currentBlockingQueueDetector();
        if (detector != null) {
            detector.observeQueue(receiver);
        }
        Object taken = receiver.poll(timeout, unit);
        if (detector != null) {
            detector.recordPoll(receiver, receiver.getClass().getName(), taken != null);
        }
        AgentCollectionHooks.headSeen(receiver, taken);
        TelemetryRegistry.ownershipTaken(taken, receiver);
        return taken;
    }

    /**
     * Weaves {@code BlockingQueue.poll()}.
     *
     * @param receiver the queue
     * @return the head of the queue, or {@code null} when it was empty
     */
    public static Object poll(BlockingQueue<Object> receiver) {
        return poll(receiver, false);
    }

    /**
     * Weaves {@code BlockingQueue.poll()} where the call site dereferences the result without
     * testing it for {@code null} (#1278): judged as the act half of a check-then-act, as
     * {@code remove} is, where {@link #poll(BlockingQueue)} is the safe take that ends the check.
     *
     * @param receiver the queue
     * @return the head of the queue, or {@code null} when it was empty
     * @since 1.15.0
     */
    public static Object pollUnchecked(BlockingQueue<Object> receiver) {
        return poll(receiver, true);
    }

    /**
     * Weaves {@code Timer.schedule(TimerTask, long)}: the task is recorded before the timer can run
     * it, so the timer thread is attributed to this run while it runs it (#1351).
     *
     * @param timer the timer the call site schedules on, which runs the task on its own thread
     * @param task  the task handed over, recorded by identity before the timer can run it
     * @param delay the delay in milliseconds
     * @since 1.15.0
     */
    public static void timerSchedule(java.util.Timer timer, java.util.TimerTask task, long delay) {
        ControlledSchedule.point();
        AgentHandOffHooks.timerTaskScheduled(task, false);
        timer.schedule(task, delay);
    }

    /**
     * Weaves {@code Timer.schedule(TimerTask, Date)}, as {@link #timerSchedule(java.util.Timer, java.util.TimerTask, long)}.
     *
     * @param timer the timer the call site schedules on, which runs the task on its own thread
     * @param task  the task handed over, recorded by identity before the timer can run it
     * @param time  when to run it
     * @since 1.15.0
     */
    public static void timerSchedule(java.util.Timer timer, java.util.TimerTask task, java.util.Date time) {
        ControlledSchedule.point();
        AgentHandOffHooks.timerTaskScheduled(task, false);
        timer.schedule(task, time);
    }

    /**
     * Weaves {@code Timer.schedule(TimerTask, long, long)}, a periodic task (#1351).
     *
     * @param timer  the timer the call site schedules on, which runs the task on its own thread
     * @param task   the task handed over, recorded by identity before the timer can run it
     * @param delay  the delay in milliseconds
     * @param period the period in milliseconds
     * @since 1.15.0
     */
    public static void timerSchedule(java.util.Timer timer, java.util.TimerTask task, long delay, long period) {
        ControlledSchedule.point();
        AgentHandOffHooks.timerTaskScheduled(task, true);
        timer.schedule(task, delay, period);
    }

    /**
     * Weaves {@code Timer.schedule(TimerTask, Date, long)}, a periodic task (#1351).
     *
     * @param timer     the timer the call site schedules on, which runs the task on its own thread
     * @param task      the task handed over, recorded by identity before the timer can run it
     * @param firstTime when to run it first
     * @param period    the period in milliseconds
     * @since 1.15.0
     */
    public static void timerSchedule(java.util.Timer timer, java.util.TimerTask task, java.util.Date firstTime,
                                     long period) {
        ControlledSchedule.point();
        AgentHandOffHooks.timerTaskScheduled(task, true);
        timer.schedule(task, firstTime, period);
    }

    /**
     * Weaves {@code Timer.scheduleAtFixedRate(TimerTask, long, long)}, a periodic task (#1351).
     *
     * @param timer  the timer the call site schedules on, which runs the task on its own thread
     * @param task   the task handed over, recorded by identity before the timer can run it
     * @param delay  the delay in milliseconds
     * @param period the period in milliseconds
     * @since 1.15.0
     */
    public static void timerScheduleAtFixedRate(java.util.Timer timer, java.util.TimerTask task, long delay,
                                                long period) {
        ControlledSchedule.point();
        AgentHandOffHooks.timerTaskScheduled(task, true);
        timer.scheduleAtFixedRate(task, delay, period);
    }

    /**
     * Weaves {@code Timer.scheduleAtFixedRate(TimerTask, Date, long)}, a periodic task (#1351).
     *
     * @param timer     the timer the call site schedules on, which runs the task on its own thread
     * @param task      the task handed over, recorded by identity before the timer can run it
     * @param firstTime when to run it first
     * @param period    the period in milliseconds
     * @since 1.15.0
     */
    public static void timerScheduleAtFixedRate(java.util.Timer timer, java.util.TimerTask task,
                                                java.util.Date firstTime, long period) {
        ControlledSchedule.point();
        AgentHandOffHooks.timerTaskScheduled(task, true);
        timer.scheduleAtFixedRate(task, firstTime, period);
    }

    /**
     * Inserted at the entry of a woven {@code TimerTask} subclass's {@code run()} (#1351): on a
     * timer thread, for a task a woven schedule recorded, attributes the thread to the scheduler's
     * run until {@link #timerTaskEnded}. Anywhere else it does nothing.
     *
     * @param task the task whose {@code run()} began
     * @since 1.15.0
     */
    public static void timerTaskStarting(java.util.TimerTask task) {
        AgentHandOffHooks.timerTaskStarting(task);
    }

    /**
     * Inserted before each return of a woven {@code TimerTask} subclass's {@code run()}, undoing
     * {@link #timerTaskStarting} (#1351).
     *
     * @param task the task whose {@code run()} returned
     * @since 1.15.0
     */
    public static void timerTaskEnded(java.util.TimerTask task) {
        AgentHandOffHooks.timerTaskEnded(task);
    }

    private static Object poll(BlockingQueue<Object> receiver, boolean unchecked) {
        ControlledSchedule.point();
        AgentDeadlineHooks.written(receiver, false, "poll"); // as Queue.poll's hook does (#2186)
        BlockingQueueDetector detector = AsyncTestContext.currentBlockingQueueDetector();
        if (detector != null) {
            detector.observeQueue(receiver);
        }
        Object taken = receiver.poll();
        if (detector != null) {
            // An unchecked poll is judged against the thread's pending isEmpty or peek (#1278)
            // before recordPoll ends that check, as it does for the safe take (#1249).
            if (unchecked) {
                detector.agentUncheckedPoll(receiver, taken);
            }
            detector.recordPoll(receiver, receiver.getClass().getName(), taken != null);
        }
        AgentCollectionHooks.headSeen(receiver, taken); // withdraws a pending isEmpty, as Queue.poll's does (#2115)
        TelemetryRegistry.ownershipTaken(taken, receiver);
        return taken;
    }

    /**
     * Weaves {@code BlockingQueue.take()}.
     *
     * <p>A take hands the head to this thread exactly as {@code poll} does, so it is reported the
     * same way, with the queue as container (#664). Unwoven, it left the offer that put the element
     * there on record, and an element put back by another thread through a call nothing observes
     * then named the first offerer as owner of its next generation.
     *
     * @param receiver the queue
     * @return the head of the queue
     * @throws InterruptedException if interrupted while waiting
     * @since 1.12.2
     */
    public static Object take(BlockingQueue<Object> receiver) throws InterruptedException {
        ControlledSchedule.point();
        if (receiver.isEmpty()) {
            blocking("BlockingQueue.take", false);
        }
        BlockingQueueDetector detector = AsyncTestContext.currentBlockingQueueDetector();
        if (detector != null) {
            detector.observeQueue(receiver);
        }
        Object taken = receiver.take();
        if (detector != null) {
            detector.recordTake(receiver, receiver.getClass().getName());
        }
        TelemetryRegistry.ownershipTaken(taken, receiver);
        return taken;
    }

    /**
     * Weaves {@code BlockingQueue.drainTo(Collection)}.
     *
     * <p>The elements move into {@code target} without being named one by one, so the drain is
     * reported as a whole: every offer into this queue recorded before it is stale (#664). The
     * happens-before model is told per element where the target is a list (#1295).
     *
     * @param receiver the queue
     * @param target   the collection the elements move to
     * @return how many elements moved
     * @since 1.12.2
     */
    public static int drainTo(BlockingQueue<Object> receiver, Collection<Object> target) {
        ControlledSchedule.point();
        BlockingQueueDetector detector = AsyncTestContext.currentBlockingQueueDetector();
        if (detector != null) {
            detector.observeQueue(receiver);
        }
        List<Object> moved = notesMoves(receiver, target) ? new ArrayList<>() : null;
        int drained = receiver.drainTo(moved == null ? target : noting(target, moved));
        TelemetryRegistry.ownershipDrained(receiver);
        receiveDrained(receiver, target, drained, moved);
        return drained;
    }

    /**
     * The acquire half of a drain (#1295): the calling thread receives what each element's offer
     * published, as a {@code take} of it would have.
     *
     * <p>A {@code List} target says which elements moved: a drain appends, so they are its last
     * {@code drained}. Any other target, a set above all, does not, so the drain was handed a
     * {@link #noting} wrapper that listed each element on its way in (#1294). Either way they are
     * received only once the drain has returned. A target another thread changes during the drain
     * may name the wrong elements; the drain's own contract already leaves that undefined.
     */
    private static void receiveDrained(BlockingQueue<Object> receiver, @Nullable Collection<Object> target,
                                       int drained, @Nullable List<Object> noted) {
        if (noted != null) {
            for (Object element : noted) {
                HappensBefore.acquire(element);
            }
            return;
        }
        if (drained <= 0 || !(target instanceof List<Object> list)
                || !HappensBefore.publishesElements(receiver)) {
            return;
        }
        try {
            int size = list.size();
            for (Iterator<Object> moved = list.listIterator(Math.max(0, size - drained)); moved.hasNext();) {
                HappensBefore.acquire(moved.next());
            }
        } catch (RuntimeException ignored) { // NOPMD - recording never fails the caller
            // A list that cannot be walked now leaves the drain as it was before #1295.
        }
    }

    /**
     * {@return whether a drain into {@code target} must list what it moves to receive it (#1294)}
     * A list already says what moved; the queue itself and null must reach the drain as they
     * are, so it still refuses them.
     */
    @SuppressWarnings("ReferenceEquality") // the drain refuses itself by identity
    private static boolean notesMoves(BlockingQueue<Object> receiver, @Nullable Collection<Object> target) {
        return target != null && !(target instanceof List) && target != receiver // NOPMD CompareObjectsWithEquals - identity
                && HappensBefore.publishesElements(receiver);
    }

    /**
     * {@return what a drain into anything but a list is handed instead of {@code target}} Each
     * {@code add} goes to the target unchanged and lists the element in {@code moved}, which
     * {@link #receiveDrained} acquires once the drain has returned (#1294). Every JDK blocking
     * queue drains through {@code add}; {@code addAll} comes to it through
     * {@code AbstractCollection}.
     */
    private static Collection<Object> noting(Collection<Object> target, List<Object> moved) {
        return new java.util.AbstractCollection<>() {
            @Override
            public boolean add(Object element) {
                boolean added = target.add(element);
                moved.add(element);
                return added;
            }

            @Override
            public Iterator<Object> iterator() {
                return target.iterator();
            }

            @Override
            public int size() {
                return target.size();
            }
        };
    }

    /**
     * Weaves {@code BlockingQueue.drainTo(Collection, int)}, reported like {@link #drainTo(BlockingQueue, Collection)}.
     *
     * @param receiver    the queue
     * @param target      the collection the elements move to
     * @param maxElements the most elements to move
     * @return how many elements moved
     * @since 1.12.2
     */
    public static int drainTo(BlockingQueue<Object> receiver, Collection<Object> target,
                              int maxElements) {
        ControlledSchedule.point();
        BlockingQueueDetector detector = AsyncTestContext.currentBlockingQueueDetector();
        if (detector != null) {
            detector.observeQueue(receiver);
        }
        List<Object> moved = notesMoves(receiver, target) ? new ArrayList<>() : null;
        int drained = receiver.drainTo(moved == null ? target : noting(target, moved), maxElements);
        TelemetryRegistry.ownershipDrained(receiver);
        receiveDrained(receiver, target, drained, moved);
        return drained;
    }

    /**
     * Weaves {@code BlockingQueue.put(Object)}.
     *
     * @param receiver the queue
     * @param element  the element to add
     * @throws InterruptedException if interrupted while waiting for space
     */
    public static void put(BlockingQueue<Object> receiver, Object element)
            throws InterruptedException {
        ControlledSchedule.point();
        BlockingQueueDetector detector = AsyncTestContext.currentBlockingQueueDetector();
        if (detector != null) {
            detector.observeQueue(receiver);
        }
        TelemetryRegistry.ownershipOffered(element, receiver);
        AgentCollectionHooks.elementAdding(receiver, element); // a queue held as a map's value (#2102)
        HandedTask again = requeued(receiver, element); // by a pool's own execute (#2229)
        boolean accepted = false;
        try {
            receiver.put(again == null ? element : again);
            accepted = true;
        } finally {
            if (!accepted) { // the call threw: nothing was handed over (#742)
                TelemetryRegistry.ownershipRefused(element, receiver);
                if (again != null) {
                    again.abandoned();
                }
            }
        }
        if (detector != null) {
            detector.recordPut(receiver, receiver.getClass().getName());
        }
    }

    // ---- CompletableFuture, Future, ExecutorService and Exchanger hand-offs (#741) -------------
    //
    // Each of these hands what one thread did to another at a point the java.util.concurrent
    // package javadoc names: a completion before a join or get that observes it, a submission
    // before the task runs and the task before the get that returns, each side of an exchange
    // before its partner's return. The hooks feed exactly those points to HappensBefore: release
    // before the call, acquire after it returned, and a release the call refused withdrawn.

    /**
     * Weaves {@code CompletableFuture.complete(Object)}: the completing thread's accesses are
     * published to whoever observes the completion (#741). A future that was already complete
     * refuses the value, and the release is withdrawn.
     *
     * @param receiver the future
     * @param value    the value to complete it with
     * @return whether this call completed the future
     * @since 1.12.3
     */
    public static boolean complete(CompletableFuture<Object> receiver, @Nullable Object value) {
        ControlledSchedule.point();
        Completion completion = Completion.of(receiver, value);
        boolean completed = false;
        try {
            completed = receiver.complete(value);
        } finally {
            completion.returned(completed); // already complete, or the call threw: nothing was published
        }
        return completed || foundDone(receiver);
    }

    /** {@return false} Orders the calling thread, whose call to make {@code future} done was refused, after what did. */
    private static boolean foundDone(Future<?> future) {
        if (FinishedFutures.isKnownDone(future)) {
            observed(future, Submissions.peek(future));
        }
        return false;
    }

    /**
     * Weaves {@code CompletableFuture.completeExceptionally(Throwable)}, a completion like
     * {@link #complete}: a join that throws with the failure observed it too (#741).
     *
     * @param receiver the future
     * @param failure  the exception to complete it with
     * @return whether this call completed the future
     * @since 1.12.3
     */
    public static boolean completeExceptionally(CompletableFuture<Object> receiver,
                                                Throwable failure) {
        ControlledSchedule.point();
        Completion completion = Completion.of(receiver, null);
        boolean completed = false;
        try {
            completed = receiver.completeExceptionally(failure);
        } finally {
            completion.returned(completed);
        }
        return completed || foundDone(receiver);
    }

    /** Tells the run's obtrude detector: the call is the finding, whether or not it then throws. */
    private static void noteObtrude(CompletableFuture<Object> receiver) {
        CompletableFutureObtrudeDetector detector =
                AsyncTestContext.currentCompletableFutureObtrudeDetector();
        if (detector != null) {
            detector.recordObtrude(receiver, "CompletableFuture", Thread.currentThread());
        }
    }

    /**
     * Weaves {@code CompletableFuture.obtrudeValue(Object)}, which completes the future whatever
     * it held (#741).
     *
     * @param receiver the future
     * @param value    the value it now holds
     * @since 1.12.3
     */
    public static void obtrudeValue(CompletableFuture<Object> receiver, @Nullable Object value) {
        ControlledSchedule.point();
        noteObtrude(receiver);
        Completion completion = Completion.replacing(receiver);
        boolean obtruded = false;
        try {
            receiver.obtrudeValue(value);
            obtruded = true;
        } finally {
            completion.returned(obtruded);
        }
    }

    /**
     * Weaves {@code CompletableFuture.obtrudeException(Throwable)}, which completes the future
     * exceptionally whatever it held (#741).
     *
     * @param receiver the future
     * @param failure  the exception it now holds
     * @since 1.12.3
     */
    public static void obtrudeException(CompletableFuture<Object> receiver, Throwable failure) {
        ControlledSchedule.point();
        noteObtrude(receiver);
        Completion completion = Completion.replacing(receiver);
        boolean obtruded = false;
        try {
            receiver.obtrudeException(failure);
            obtruded = true;
        } finally {
            completion.returned(obtruded);
        }
    }

    /**
     * Weaves {@code CompletableFuture.join()}: a join that returned, or threw the exception the
     * future completed with, observed the completion and is ordered after it (#741).
     *
     * @param receiver the future
     * @return its value
     * @since 1.12.3
     */
    public static @Nullable Object join(CompletableFuture<Object> receiver) {
        awaitingResult(receiver);
        if (!FinishedFutures.isDone(receiver)) {
            awaitedFromAPool(receiver);
            blocking("CompletableFuture.join", true);
        }
        Object siblingPool = siblingWaitBegins(receiver);
        Object lockScope = FinishedFutures.isDone(receiver) ? null : LockOrderValidator.waitStarting();
        Object value;
        try {
            value = receiver.join();
        } catch (CompletionException failed) {
            completionObserved(receiver);
            throw failed;
        } catch (CancellationException cancelled) {
            cancellationObserved(receiver);
            throw cancelled;
        } finally {
            LockOrderValidator.waitEnded(lockScope);
            siblingWaitEnds(siblingPool);
        }
        completionObserved(receiver);
        return value;
    }

    /**
     * Weaves {@code Future.get()}: a get that returned, or threw the task's exception, observed
     * the completion and is ordered after it (#741). Matches a {@code CompletableFuture.get} as
     * well, which is the same method.
     *
     * @param receiver the future
     * @return its value
     * @throws InterruptedException if interrupted while waiting
     * @throws ExecutionException   if the task completed exceptionally
     * @since 1.12.3
     */
    public static @Nullable Object get(Future<Object> receiver)
            throws InterruptedException, ExecutionException {
        awaitingResult(receiver);
        if (!FinishedFutures.isDone(receiver)) {
            blockingOn(receiver);
        }
        Object siblingPool = siblingWaitBegins(receiver);
        Object lockScope = FinishedFutures.isDone(receiver) ? null : LockOrderValidator.waitStarting();
        Object value;
        try {
            value = receiver.get();
        } catch (ExecutionException failed) {
            completionObserved(receiver);
            failureRead(receiver);
            throw failed;
        } catch (CancellationException cancelled) {
            cancellationObserved(receiver);
            throw cancelled;
        } finally {
            LockOrderValidator.waitEnded(lockScope);
            siblingWaitEnds(siblingPool);
        }
        completionObserved(receiver);
        return value;
    }

    /**
     * Weaves {@code Future.get(long, TimeUnit)}, as {@link #get(Future)}; a get that timed out
     * observed nothing.
     *
     * <p>Under a controlled schedule this is a plain point, not a wait for the task as the untimed
     * get is: waiting there until the task was done overrode the caller's timeout, so a get that
     * should have timed out returned the value and the code under test took a branch it cannot take
     * for real (#1495). A timed {@code Thread.join} is not waited for either.
     *
     * @param receiver the future
     * @param timeout  how long to wait
     * @param unit     the unit of {@code timeout}
     * @return its value
     * @throws InterruptedException if interrupted while waiting
     * @throws ExecutionException   if the task completed exceptionally
     * @throws TimeoutException     if the wait timed out
     * @since 1.12.3
     */
    public static @Nullable Object get(Future<Object> receiver, long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        ControlledSchedule.point();
        if (!FinishedFutures.isDone(receiver)) {
            blockingOn(receiver);
        }
        Object siblingPool = siblingWaitBegins(receiver);
        Object lockScope = FinishedFutures.isDone(receiver) ? null : LockOrderValidator.waitStarting();
        Object value;
        try {
            value = receiver.get(timeout, unit);
        } catch (ExecutionException failed) {
            completionObserved(receiver);
            failureRead(receiver);
            throw failed;
        } catch (CancellationException cancelled) {
            cancellationObserved(receiver);
            throw cancelled;
        } catch (TimeoutException late) {
            // The caller stops waiting: what the task writes from here on outlives its deadline (#2186).
            AgentDeadlineHooks.missed(receiver);
            throw late;
        } finally {
            LockOrderValidator.waitEnded(lockScope);
            siblingWaitEnds(siblingPool);
        }
        completionObserved(receiver);
        return value;
    }

    /**
     * Weaves {@code ProcessBuilder.start()}: the child is started, then recorded on
     * {@code PROCESS_STREAM_STARVATION} with its builder, which alone tells a stderr merged into
     * stdout from a pipe on Linux.
     *
     * @param receiver the builder
     * @return the started child
     * @throws IOException if the child cannot be started
     * @since 1.13.2
     */
    public static Process processBuilderStart(ProcessBuilder receiver) throws IOException {
        ControlledSchedule.point();
        Process process = receiver.start();
        started(receiver, process);
        return process;
    }

    /**
     * Weaves {@code ProcessBuilder.startPipeline(List)}, as {@link #processBuilderStart} for each
     * builder and the child it started.
     *
     * @param builders the builders, in pipeline order
     * @return the started children, in the same order
     * @throws IOException if a child cannot be started
     * @since 1.13.2
     */
    public static List<Process> processBuilderStartPipeline(List<ProcessBuilder> builders)
            throws IOException {
        ControlledSchedule.point();
        List<Process> processes = ProcessBuilder.startPipeline(builders);
        for (int i = 0; i < processes.size() && i < builders.size(); i++) {
            started(builders.get(i), processes.get(i));
        }
        return processes;
    }

    /**
     * Weaves {@code Process.waitFor()}: the wait is recorded on
     * {@code PROCESS_STREAM_STARVATION} with the output pipes no thread had taken yet, then made.
     *
     * @param receiver the child process
     * @return its exit value
     * @throws InterruptedException if interrupted while waiting
     * @since 1.13.2
     */
    public static int processWaitFor(Process receiver) throws InterruptedException {
        ControlledSchedule.point();
        waitingFor(receiver);
        return receiver.waitFor();
    }

    /**
     * Weaves {@code Process.waitFor(long, TimeUnit)}, as {@link #processWaitFor(Process)}: a wait
     * with a timeout still waits on a child that cannot finish.
     *
     * @param receiver the child process
     * @param timeout  how long to wait
     * @param unit     the unit of {@code timeout}
     * @return whether the child exited in time
     * @throws InterruptedException if interrupted while waiting
     * @since 1.13.2
     */
    public static boolean processWaitFor(Process receiver, long timeout, TimeUnit unit)
            throws InterruptedException {
        ControlledSchedule.point();
        waitingFor(receiver);
        return receiver.waitFor(timeout, unit);
    }

    /**
     * Weaves {@code Process.waitFor(Duration)}, as {@link #processWaitFor(Process)}. The method
     * exists from JDK 25 and the library compiles for 21, so it is called through a handle
     * resolved once; on an older JDK no call site can carry this descriptor, and the hook is
     * never reached.
     *
     * @param receiver the child process
     * @param duration how long to wait
     * @return whether the child exited in time
     * @throws InterruptedException if interrupted while waiting
     * @since 1.13.2
     */
    public static boolean processWaitFor(Process receiver, Duration duration)
            throws InterruptedException {
        ControlledSchedule.point();
        waitingFor(receiver);
        MethodHandle waitFor = WAIT_FOR_DURATION;
        if (waitFor == null) {
            throw new UnsupportedOperationException("Process.waitFor(Duration) needs JDK 25");
        }
        try {
            return (boolean) waitFor.invokeExact(receiver, duration);
        } catch (InterruptedException | RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new UndeclaredThrowableException(t);
        }
    }

    /** {@code Process.waitFor(Duration)}, or {@code null} before JDK 25. */
    private static final @Nullable MethodHandle WAIT_FOR_DURATION = waitForDuration();

    private static @Nullable MethodHandle waitForDuration() {
        try {
            return MethodHandles.publicLookup().findVirtual(Process.class, "waitFor",
                    MethodType.methodType(boolean.class, Duration.class));
        } catch (NoSuchMethodException | IllegalAccessException beforeJdk25) {
            return null;
        }
    }

    /**
     * Weaves {@code Process.getInputStream()}: with {@code PROCESS_STREAM_STARVATION} on, the caller
     * gets the child's stdout pipe in a stream that notes who reads it and whether it reached its
     * end, so a pipe taken before a wait but read only after it is told from one read first (#998).
     * Otherwise the pipe itself.
     *
     * @param receiver the child process
     * @return the stream
     * @since 1.13.2
     */
    public static InputStream processInputStream(Process receiver) {
        ControlledSchedule.point();
        return observed(receiver, ProcessStreamStarvationDetector.Stream.STDOUT, receiver.getInputStream());
    }

    /**
     * Weaves {@code Process.getErrorStream()}, as {@link #processInputStream} for stderr.
     *
     * @param receiver the child process
     * @return the stream
     * @since 1.13.2
     */
    public static InputStream processErrorStream(Process receiver) {
        ControlledSchedule.point();
        return observed(receiver, ProcessStreamStarvationDetector.Stream.STDERR, receiver.getErrorStream());
    }

    /**
     * Weaves {@code Process.inputReader()}, as {@link #processInputStream}.
     *
     * @param receiver the child process
     * @return the reader
     * @since 1.13.2
     */
    public static BufferedReader processInputReader(Process receiver) {
        ControlledSchedule.point();
        streamTaken(receiver, ProcessStreamStarvationDetector.Stream.STDOUT);
        return receiver.inputReader();
    }

    /**
     * Weaves {@code Process.inputReader(Charset)}, as {@link #processInputStream}.
     *
     * @param receiver the child process
     * @param charset  the charset to decode with
     * @return the reader
     * @since 1.13.2
     */
    public static BufferedReader processInputReader(Process receiver, Charset charset) {
        ControlledSchedule.point();
        streamTaken(receiver, ProcessStreamStarvationDetector.Stream.STDOUT);
        return receiver.inputReader(charset);
    }

    /**
     * Weaves {@code Process.errorReader()}, as {@link #processErrorStream}.
     *
     * @param receiver the child process
     * @return the reader
     * @since 1.13.2
     */
    public static BufferedReader processErrorReader(Process receiver) {
        ControlledSchedule.point();
        streamTaken(receiver, ProcessStreamStarvationDetector.Stream.STDERR);
        return receiver.errorReader();
    }

    /**
     * Weaves {@code Process.errorReader(Charset)}, as {@link #processErrorStream}.
     *
     * @param receiver the child process
     * @param charset  the charset to decode with
     * @return the reader
     * @since 1.13.2
     */
    public static BufferedReader processErrorReader(Process receiver, Charset charset) {
        ControlledSchedule.point();
        streamTaken(receiver, ProcessStreamStarvationDetector.Stream.STDERR);
        return receiver.errorReader(charset);
    }

    private static void started(ProcessBuilder builder, Process process) {
        ProcessStreamStarvationDetector detector = AsyncTestContext.currentProcessStreamStarvationDetector();
        if (detector != null) {
            detector.recordStarted(builder, process);
        }
    }

    private static void waitingFor(Process process) {
        ProcessStreamStarvationDetector detector = AsyncTestContext.currentProcessStreamStarvationDetector();
        if (detector != null) {
            detector.recordWaitFor(process, Thread.currentThread());
        }
    }

    /**
     * Weaves {@code PipedOutputStream.write(int)}: the write is recorded against the pipe's reading
     * end, so one thread on both ends of a pair is reported (#994).
     *
     * @param receiver the writing end
     * @param b        the byte
     * @throws IOException as the write does
     * @since 1.13.2
     */
    public static void pipedWrite(java.io.PipedOutputStream receiver, int b) throws IOException {
        ControlledSchedule.point();
        pipeWritten(receiver);
        receiver.write(b);
    }

    /**
     * Weaves {@code PipedOutputStream.write(byte[], int, int)}, as {@link #pipedWrite(java.io.PipedOutputStream, int)}.
     *
     * @param receiver the writing end
     * @param b        the bytes
     * @param off      the first byte to write
     * @param len      how many to write
     * @throws IOException as the write does
     * @since 1.13.2
     */
    public static void pipedWrite(java.io.PipedOutputStream receiver, byte[] b, int off, int len)
            throws IOException {
        ControlledSchedule.point();
        pipeWritten(receiver);
        receiver.write(b, off, len);
    }

    /**
     * Weaves {@code PipedOutputStream.write(byte[])}, as {@link #pipedWrite(java.io.PipedOutputStream, int)}.
     *
     * @param receiver the writing end
     * @param b        the bytes
     * @throws IOException as the write does
     * @since 1.13.2
     */
    public static void pipedWrite(java.io.PipedOutputStream receiver, byte[] b) throws IOException {
        ControlledSchedule.point();
        pipeWritten(receiver);
        receiver.write(b);
    }

    /**
     * Weaves {@code PipedInputStream.read()}: the read is recorded against the pipe (#994).
     *
     * @param receiver the reading end
     * @return what the read returns
     * @throws IOException as the read does
     * @since 1.13.2
     */
    public static int pipedRead(java.io.PipedInputStream receiver) throws IOException {
        ControlledSchedule.point();
        pipeRead(receiver);
        return receiver.read();
    }

    /**
     * Weaves {@code PipedInputStream.read(byte[], int, int)}, as {@link #pipedRead(java.io.PipedInputStream)}.
     *
     * @param receiver the reading end
     * @param b        where to read into
     * @param off      the first index to fill
     * @param len      how many bytes at most
     * @return what the read returns
     * @throws IOException as the read does
     * @since 1.13.2
     */
    public static int pipedRead(java.io.PipedInputStream receiver, byte[] b, int off, int len)
            throws IOException {
        ControlledSchedule.point();
        pipeRead(receiver);
        return receiver.read(b, off, len);
    }

    /**
     * Weaves {@code PipedInputStream.read(byte[])}, as {@link #pipedRead(java.io.PipedInputStream)}.
     *
     * @param receiver the reading end
     * @param b        where to read into
     * @return what the read returns
     * @throws IOException as the read does
     * @since 1.13.2
     */
    public static int pipedRead(java.io.PipedInputStream receiver, byte[] b) throws IOException {
        ControlledSchedule.point();
        pipeRead(receiver);
        return receiver.read(b);
    }

    private static void pipeWritten(java.io.PipedOutputStream out) {
        ProcessStreamStarvationDetector detector = AsyncTestContext.currentProcessStreamStarvationDetector();
        if (detector != null) {
            detector.agentPipeWrite(out, Thread.currentThread());
        }
    }

    private static void pipeRead(java.io.PipedInputStream in) {
        ProcessStreamStarvationDetector detector = AsyncTestContext.currentProcessStreamStarvationDetector();
        if (detector != null) {
            detector.recordPipeRead(in, Thread.currentThread());
        }
    }

    private static InputStream observed(Process process, ProcessStreamStarvationDetector.Stream stream,
                                        InputStream raw) {
        ProcessStreamStarvationDetector detector = AsyncTestContext.currentProcessStreamStarvationDetector();
        return detector == null ? raw : detector.observeStream(process, stream, raw);
    }

    private static void streamTaken(Process process, ProcessStreamStarvationDetector.Stream stream) {
        ProcessStreamStarvationDetector detector = AsyncTestContext.currentProcessStreamStarvationDetector();
        if (detector != null) {
            detector.recordStreamTaken(process, stream);
        }
    }

    /**
     * Weaves {@code CompletableFuture.thenApply(Function)}: the function runs wrapped, after this
     * thread's clock and the completion it follows, and a join of the returned stage on this thread
     * is ordered after it (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> thenApply(
            CompletableFuture<Object> receiver,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(function), receiver, null);
        return Submissions.remember(receiver.thenApply(stage), stage);
    }

    /**
     * Weaves {@code CompletableFuture.thenApplyAsync(Function)}, as {@link
     * #thenApply(CompletableFuture, Function)}.
     *
     * @param receiver the stage the function follows
     * @param function what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> thenApplyAsync(
            CompletableFuture<Object> receiver,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(function), receiver, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.thenApplyAsync(stage), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.thenApplyAsync(Function, Executor)}, as {@link
     * #thenApply(CompletableFuture, Function)}.
     *
     * @param receiver the stage the function follows
     * @param function what runs next; the thread running it receives this thread's clock first
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> thenApplyAsync(
            CompletableFuture<Object> receiver,
            Function<Object, Object> function,
            Executor executor) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(function), receiver, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.thenApplyAsync(stage, executor), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.thenAccept(Consumer)}: the function runs wrapped, after this
     * thread's clock and the completion it follows, and a join of the returned stage on this thread
     * is ordered after it (#741).
     *
     * @param receiver the stage the function follows
     * @param action what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Void> thenAccept(
            CompletableFuture<Object> receiver,
            Consumer<Object> action) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), receiver, null);
        return Submissions.remember(receiver.thenAccept(stage), stage);
    }

    /**
     * Weaves {@code CompletableFuture.thenAcceptAsync(Consumer)}, as {@link
     * #thenAccept(CompletableFuture, Consumer)}.
     *
     * @param receiver the stage the function follows
     * @param action what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Void> thenAcceptAsync(
            CompletableFuture<Object> receiver,
            Consumer<Object> action) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), receiver, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.thenAcceptAsync(stage), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.thenAcceptAsync(Consumer, Executor)}, as {@link
     * #thenAccept(CompletableFuture, Consumer)}.
     *
     * @param receiver the stage the function follows
     * @param action what runs next; the thread running it receives this thread's clock first
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Void> thenAcceptAsync(
            CompletableFuture<Object> receiver,
            Consumer<Object> action,
            Executor executor) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), receiver, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.thenAcceptAsync(stage, executor), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.thenRun(Runnable)}: the function runs wrapped, after this
     * thread's clock and the completion it follows, and a join of the returned stage on this thread
     * is ordered after it (#741).
     *
     * @param receiver the stage the function follows
     * @param action what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Void> thenRun(
            CompletableFuture<Object> receiver,
            Runnable action) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), receiver, null);
        return Submissions.remember(receiver.thenRun(stage), stage);
    }

    /**
     * Weaves {@code CompletableFuture.thenRunAsync(Runnable)}, as {@link
     * #thenRun(CompletableFuture, Runnable)}.
     *
     * @param receiver the stage the function follows
     * @param action what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Void> thenRunAsync(
            CompletableFuture<Object> receiver,
            Runnable action) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), receiver, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.thenRunAsync(stage), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.thenRunAsync(Runnable, Executor)}, as {@link
     * #thenRun(CompletableFuture, Runnable)}.
     *
     * @param receiver the stage the function follows
     * @param action what runs next; the thread running it receives this thread's clock first
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Void> thenRunAsync(
            CompletableFuture<Object> receiver,
            Runnable action,
            Executor executor) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), receiver, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.thenRunAsync(stage, executor), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.thenCombine(CompletionStage, BiFunction)}: the function runs
     * wrapped, after this thread's clock and the completions it follows, and a join of the returned
     * stage on this thread is ordered after it (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage, which must also complete before the function runs
     * @param function what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> thenCombine(
            CompletableFuture<Object> receiver,
            CompletionStage<Object> other,
            BiFunction<Object, Object, Object> function) {
        ControlledSchedule.point();
        StageBiFunction stage =
                new StageBiFunction(Objects.requireNonNull(function), receiver, other);
        return Submissions.remember(receiver.thenCombine(other, stage), stage);
    }

    /**
     * Weaves {@code CompletableFuture.thenCombineAsync(CompletionStage, BiFunction)}, as {@link
     * #thenCombine(CompletableFuture, CompletionStage, BiFunction)}.
     *
     * @param receiver the stage the function follows
     * @param other the second stage, which must also complete before the function runs
     * @param function what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> thenCombineAsync(
            CompletableFuture<Object> receiver,
            CompletionStage<Object> other,
            BiFunction<Object, Object, Object> function) {
        ControlledSchedule.point();
        StageBiFunction stage =
                new StageBiFunction(Objects.requireNonNull(function), receiver, other);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.thenCombineAsync(other, stage), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.thenCombineAsync(CompletionStage, BiFunction, Executor)}, as
     * {@link #thenCombine(CompletableFuture, CompletionStage, BiFunction)}.
     *
     * @param receiver the stage the function follows
     * @param other the second stage, which must also complete before the function runs
     * @param function what runs next; the thread running it receives this thread's clock first
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> thenCombineAsync(
            CompletableFuture<Object> receiver,
            CompletionStage<Object> other,
            BiFunction<Object, Object, Object> function,
            Executor executor) {
        ControlledSchedule.point();
        StageBiFunction stage =
                new StageBiFunction(Objects.requireNonNull(function), receiver, other);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.thenCombineAsync(other, stage, executor), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.thenAcceptBoth(CompletionStage, BiConsumer)}: the function
     * runs wrapped, after this thread's clock and the completions it follows, and a join of the
     * returned stage on this thread is ordered after it (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage, which must also complete before the function runs
     * @param action what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Void> thenAcceptBoth(
            CompletableFuture<Object> receiver,
            CompletionStage<Object> other,
            BiConsumer<Object, Object> action) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), receiver, other);
        return Submissions.remember(receiver.thenAcceptBoth(other, stage), stage);
    }

    /**
     * Weaves {@code CompletableFuture.thenAcceptBothAsync(CompletionStage, BiConsumer)}, as {@link
     * #thenAcceptBoth(CompletableFuture, CompletionStage, BiConsumer)}.
     *
     * @param receiver the stage the function follows
     * @param other the second stage, which must also complete before the function runs
     * @param action what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Void> thenAcceptBothAsync(
            CompletableFuture<Object> receiver,
            CompletionStage<Object> other,
            BiConsumer<Object, Object> action) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), receiver, other);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.thenAcceptBothAsync(other, stage), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.thenAcceptBothAsync(CompletionStage, BiConsumer, Executor)},
     * as {@link #thenAcceptBoth(CompletableFuture, CompletionStage, BiConsumer)}.
     *
     * @param receiver the stage the function follows
     * @param other the second stage, which must also complete before the function runs
     * @param action what runs next; the thread running it receives this thread's clock first
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Void> thenAcceptBothAsync(
            CompletableFuture<Object> receiver,
            CompletionStage<Object> other,
            BiConsumer<Object, Object> action,
            Executor executor) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), receiver, other);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.thenAcceptBothAsync(other, stage, executor), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.runAfterBoth(CompletionStage, Runnable)}: the function runs
     * wrapped, after this thread's clock and the completions it follows, and a join of the returned
     * stage on this thread is ordered after it (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage, which must also complete before the function runs
     * @param action what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Void> runAfterBoth(
            CompletableFuture<Object> receiver,
            CompletionStage<Object> other,
            Runnable action) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), receiver, other);
        return Submissions.remember(receiver.runAfterBoth(other, stage), stage);
    }

    /**
     * Weaves {@code CompletableFuture.runAfterBothAsync(CompletionStage, Runnable)}, as {@link
     * #runAfterBoth(CompletableFuture, CompletionStage, Runnable)}.
     *
     * @param receiver the stage the function follows
     * @param other the second stage, which must also complete before the function runs
     * @param action what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Void> runAfterBothAsync(
            CompletableFuture<Object> receiver,
            CompletionStage<Object> other,
            Runnable action) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), receiver, other);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.runAfterBothAsync(other, stage), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.runAfterBothAsync(CompletionStage, Runnable, Executor)}, as
     * {@link #runAfterBoth(CompletableFuture, CompletionStage, Runnable)}.
     *
     * @param receiver the stage the function follows
     * @param other the second stage, which must also complete before the function runs
     * @param action what runs next; the thread running it receives this thread's clock first
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Void> runAfterBothAsync(
            CompletableFuture<Object> receiver,
            CompletionStage<Object> other,
            Runnable action,
            Executor executor) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), receiver, other);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.runAfterBothAsync(other, stage, executor), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.applyToEither(CompletionStage, Function)}: the function runs
     * wrapped, after this thread's clock only, since which stage it followed is not known, and a
     * join of the returned stage on this thread is ordered after it (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage; either one completing runs the function
     * @param function what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> applyToEither(
            CompletableFuture<Object> receiver,
            CompletionStage<Object> other,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(function), null, null);
        return Submissions.remember(receiver.applyToEither(other, stage), stage);
    }

    /**
     * Weaves {@code CompletableFuture.applyToEitherAsync(CompletionStage, Function)}, as {@link
     * #applyToEither(CompletableFuture, CompletionStage, Function)}.
     *
     * @param receiver the stage the function follows
     * @param other the second stage; either one completing runs the function
     * @param function what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> applyToEitherAsync(
            CompletableFuture<Object> receiver,
            CompletionStage<Object> other,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(function), null, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.applyToEitherAsync(other, stage), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.applyToEitherAsync(CompletionStage, Function, Executor)}, as
     * {@link #applyToEither(CompletableFuture, CompletionStage, Function)}.
     *
     * @param receiver the stage the function follows
     * @param other the second stage; either one completing runs the function
     * @param function what runs next; the thread running it receives this thread's clock first
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> applyToEitherAsync(
            CompletableFuture<Object> receiver,
            CompletionStage<Object> other,
            Function<Object, Object> function,
            Executor executor) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(function), null, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.applyToEitherAsync(other, stage, executor), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.acceptEither(CompletionStage, Consumer)}: the function runs
     * wrapped, after this thread's clock only, since which stage it followed is not known, and a
     * join of the returned stage on this thread is ordered after it (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage; either one completing runs the function
     * @param action what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Void> acceptEither(
            CompletableFuture<Object> receiver,
            CompletionStage<Object> other,
            Consumer<Object> action) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), null, null);
        return Submissions.remember(receiver.acceptEither(other, stage), stage);
    }

    /**
     * Weaves {@code CompletableFuture.acceptEitherAsync(CompletionStage, Consumer)}, as {@link
     * #acceptEither(CompletableFuture, CompletionStage, Consumer)}.
     *
     * @param receiver the stage the function follows
     * @param other the second stage; either one completing runs the function
     * @param action what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Void> acceptEitherAsync(
            CompletableFuture<Object> receiver,
            CompletionStage<Object> other,
            Consumer<Object> action) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), null, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.acceptEitherAsync(other, stage), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.acceptEitherAsync(CompletionStage, Consumer, Executor)}, as
     * {@link #acceptEither(CompletableFuture, CompletionStage, Consumer)}.
     *
     * @param receiver the stage the function follows
     * @param other the second stage; either one completing runs the function
     * @param action what runs next; the thread running it receives this thread's clock first
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Void> acceptEitherAsync(
            CompletableFuture<Object> receiver,
            CompletionStage<Object> other,
            Consumer<Object> action,
            Executor executor) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), null, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.acceptEitherAsync(other, stage, executor), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.runAfterEither(CompletionStage, Runnable)}: the function runs
     * wrapped, after this thread's clock only, since which stage it followed is not known, and a
     * join of the returned stage on this thread is ordered after it (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage; either one completing runs the function
     * @param action what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Void> runAfterEither(
            CompletableFuture<Object> receiver,
            CompletionStage<Object> other,
            Runnable action) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), null, null);
        return Submissions.remember(receiver.runAfterEither(other, stage), stage);
    }

    /**
     * Weaves {@code CompletableFuture.runAfterEitherAsync(CompletionStage, Runnable)}, as {@link
     * #runAfterEither(CompletableFuture, CompletionStage, Runnable)}.
     *
     * @param receiver the stage the function follows
     * @param other the second stage; either one completing runs the function
     * @param action what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Void> runAfterEitherAsync(
            CompletableFuture<Object> receiver,
            CompletionStage<Object> other,
            Runnable action) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), null, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.runAfterEitherAsync(other, stage), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.runAfterEitherAsync(CompletionStage, Runnable, Executor)}, as
     * {@link #runAfterEither(CompletableFuture, CompletionStage, Runnable)}.
     *
     * @param receiver the stage the function follows
     * @param other the second stage; either one completing runs the function
     * @param action what runs next; the thread running it receives this thread's clock first
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Void> runAfterEitherAsync(
            CompletableFuture<Object> receiver,
            CompletionStage<Object> other,
            Runnable action,
            Executor executor) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), null, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.runAfterEitherAsync(other, stage, executor), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.thenCompose(Function)}: the function runs wrapped, after this
     * thread's clock and the completion it follows, and a join of the returned stage on this thread
     * is ordered after it (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> thenCompose(
            CompletableFuture<Object> receiver,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(function), receiver, null);
        return Submissions.remember(receiver.thenCompose(stage.composing()), stage);
    }

    /**
     * Weaves {@code CompletableFuture.thenComposeAsync(Function)}, as {@link
     * #thenCompose(CompletableFuture, Function)}.
     *
     * @param receiver the stage the function follows
     * @param function what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> thenComposeAsync(
            CompletableFuture<Object> receiver,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(function), receiver, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.thenComposeAsync(stage.composing()), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.thenComposeAsync(Function, Executor)}, as {@link
     * #thenCompose(CompletableFuture, Function)}.
     *
     * @param receiver the stage the function follows
     * @param function what runs next; the thread running it receives this thread's clock first
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> thenComposeAsync(
            CompletableFuture<Object> receiver,
            Function<Object, Object> function,
            Executor executor) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(function), receiver, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.thenComposeAsync(stage.composing(), executor), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.whenComplete(BiConsumer)}: the function runs wrapped, after
     * this thread's clock and the completion it follows, and a join of the returned stage on this
     * thread is ordered after it (#741).
     *
     * @param receiver the stage the function follows
     * @param action what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> whenComplete(
            CompletableFuture<Object> receiver,
            BiConsumer<Object, Object> action) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), receiver, null);
        return Submissions.remember(receiver.whenComplete(stage), stage);
    }

    /**
     * Weaves {@code CompletableFuture.whenCompleteAsync(BiConsumer)}, as {@link
     * #whenComplete(CompletableFuture, BiConsumer)}.
     *
     * @param receiver the stage the function follows
     * @param action what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> whenCompleteAsync(
            CompletableFuture<Object> receiver,
            BiConsumer<Object, Object> action) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), receiver, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.whenCompleteAsync(stage), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.whenCompleteAsync(BiConsumer, Executor)}, as {@link
     * #whenComplete(CompletableFuture, BiConsumer)}.
     *
     * @param receiver the stage the function follows
     * @param action what runs next; the thread running it receives this thread's clock first
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> whenCompleteAsync(
            CompletableFuture<Object> receiver,
            BiConsumer<Object, Object> action,
            Executor executor) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(action), receiver, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.whenCompleteAsync(stage, executor), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.handle(BiFunction)}: the function runs wrapped, after this
     * thread's clock and the completion it follows, and a join of the returned stage on this thread
     * is ordered after it (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> handle(
            CompletableFuture<Object> receiver,
            BiFunction<Object, Object, Object> function) {
        ControlledSchedule.point();
        StageBiFunction stage =
                new StageBiFunction(Objects.requireNonNull(function), receiver, null);
        return Submissions.remember(receiver.handle(stage.handling()), stage);
    }

    /**
     * Weaves {@code CompletableFuture.handleAsync(BiFunction)}, as {@link
     * #handle(CompletableFuture, BiFunction)}.
     *
     * @param receiver the stage the function follows
     * @param function what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> handleAsync(
            CompletableFuture<Object> receiver,
            BiFunction<Object, Object, Object> function) {
        ControlledSchedule.point();
        StageBiFunction stage =
                new StageBiFunction(Objects.requireNonNull(function), receiver, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.handleAsync(stage.handling()), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.handleAsync(BiFunction, Executor)}, as {@link
     * #handle(CompletableFuture, BiFunction)}.
     *
     * @param receiver the stage the function follows
     * @param function what runs next; the thread running it receives this thread's clock first
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> handleAsync(
            CompletableFuture<Object> receiver,
            BiFunction<Object, Object, Object> function,
            Executor executor) {
        ControlledSchedule.point();
        StageBiFunction stage =
                new StageBiFunction(Objects.requireNonNull(function), receiver, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.handleAsync(stage.handling(), executor), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.exceptionally(Function)}: the function runs wrapped, after
     * this thread's clock and the completion it follows, and a join of the returned stage on this
     * thread is ordered after it (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> exceptionally(
            CompletableFuture<Object> receiver,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(function), receiver, null);
        return Submissions.remember(receiver.exceptionally(stage.recovering()), stage);
    }

    /**
     * Weaves {@code CompletableFuture.exceptionallyAsync(Function)}, as {@link
     * #exceptionally(CompletableFuture, Function)}.
     *
     * @param receiver the stage the function follows
     * @param function what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> exceptionallyAsync(
            CompletableFuture<Object> receiver,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(function), receiver, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(receiver.exceptionallyAsync(stage.recovering()), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.exceptionallyAsync(Function, Executor)}, as {@link
     * #exceptionally(CompletableFuture, Function)}.
     *
     * @param receiver the stage the function follows
     * @param function what runs next; the thread running it receives this thread's clock first
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> exceptionallyAsync(
            CompletableFuture<Object> receiver,
            Function<Object, Object> function,
            Executor executor) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(function), receiver, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(
                    receiver.exceptionallyAsync(stage.recovering(), executor), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.exceptionallyCompose(Function)}: the function runs wrapped,
     * after this thread's clock and the completion it follows, and a join of the returned stage on
     * this thread is ordered after it (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> exceptionallyCompose(
            CompletableFuture<Object> receiver,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(function), receiver, null);
        return Submissions.remember(receiver.exceptionallyCompose(stage.recoveringBy()), stage);
    }

    /**
     * Weaves {@code CompletableFuture.exceptionallyComposeAsync(Function)}, as {@link
     * #exceptionallyCompose(CompletableFuture, Function)}.
     *
     * @param receiver the stage the function follows
     * @param function what runs next; the thread running it receives this thread's clock first
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> exceptionallyComposeAsync(
            CompletableFuture<Object> receiver,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(function), receiver, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(
                    receiver.exceptionallyComposeAsync(stage.recoveringBy()), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.exceptionallyComposeAsync(Function, Executor)}, as {@link
     * #exceptionallyCompose(CompletableFuture, Function)}.
     *
     * @param receiver the stage the function follows
     * @param function what runs next; the thread running it receives this thread's clock first
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletableFuture<Object> exceptionallyComposeAsync(
            CompletableFuture<Object> receiver,
            Function<Object, Object> function,
            Executor executor) {
        ControlledSchedule.point();
        StageFunction stage = new StageFunction(Objects.requireNonNull(function), receiver, null);
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(Submissions.remember(
                    receiver.exceptionallyComposeAsync(stage.recoveringBy(), executor), stage));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.thenApply(Function)}: on a {@code CompletableFuture}, as {@link
     * #thenApply(CompletableFuture, Function)}; any other stage gets the caller's function
     * unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Object> thenApply(
            CompletionStage<Object> receiver,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return thenApply(future, function);
        }
        return receiver.thenApply(function);
    }

    /**
     * Weaves {@code CompletionStage.thenApplyAsync(Function)}: on a {@code CompletableFuture}, as
     * {@link #thenApplyAsync(CompletableFuture, Function)}; any other stage gets the caller's
     * function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Object> thenApplyAsync(
            CompletionStage<Object> receiver,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return thenApplyAsync(future, function);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.thenApplyAsync(function));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.thenApplyAsync(Function, Executor)}: on a {@code
     * CompletableFuture}, as {@link #thenApplyAsync(CompletableFuture, Function, Executor)}; any
     * other stage gets the caller's function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Object> thenApplyAsync(
            CompletionStage<Object> receiver,
            Function<Object, Object> function,
            Executor executor) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return thenApplyAsync(future, function, executor);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.thenApplyAsync(function, executor));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.thenAccept(Consumer)}: on a {@code CompletableFuture}, as
     * {@link #thenAccept(CompletableFuture, Consumer)}; any other stage gets the caller's function
     * unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param action what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Void> thenAccept(
            CompletionStage<Object> receiver,
            Consumer<Object> action) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return thenAccept(future, action);
        }
        return receiver.thenAccept(action);
    }

    /**
     * Weaves {@code CompletionStage.thenAcceptAsync(Consumer)}: on a {@code CompletableFuture}, as
     * {@link #thenAcceptAsync(CompletableFuture, Consumer)}; any other stage gets the caller's
     * function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param action what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Void> thenAcceptAsync(
            CompletionStage<Object> receiver,
            Consumer<Object> action) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return thenAcceptAsync(future, action);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.thenAcceptAsync(action));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.thenAcceptAsync(Consumer, Executor)}: on a {@code
     * CompletableFuture}, as {@link #thenAcceptAsync(CompletableFuture, Consumer, Executor)}; any
     * other stage gets the caller's function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param action what runs next
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Void> thenAcceptAsync(
            CompletionStage<Object> receiver,
            Consumer<Object> action,
            Executor executor) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return thenAcceptAsync(future, action, executor);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.thenAcceptAsync(action, executor));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.thenRun(Runnable)}: on a {@code CompletableFuture}, as {@link
     * #thenRun(CompletableFuture, Runnable)}; any other stage gets the caller's function unwrapped,
     * since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param action what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Void> thenRun(
            CompletionStage<Object> receiver,
            Runnable action) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return thenRun(future, action);
        }
        return receiver.thenRun(action);
    }

    /**
     * Weaves {@code CompletionStage.thenRunAsync(Runnable)}: on a {@code CompletableFuture}, as
     * {@link #thenRunAsync(CompletableFuture, Runnable)}; any other stage gets the caller's
     * function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param action what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Void> thenRunAsync(
            CompletionStage<Object> receiver,
            Runnable action) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return thenRunAsync(future, action);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.thenRunAsync(action));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.thenRunAsync(Runnable, Executor)}: on a {@code
     * CompletableFuture}, as {@link #thenRunAsync(CompletableFuture, Runnable, Executor)}; any
     * other stage gets the caller's function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param action what runs next
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Void> thenRunAsync(
            CompletionStage<Object> receiver,
            Runnable action,
            Executor executor) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return thenRunAsync(future, action, executor);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.thenRunAsync(action, executor));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.thenCombine(CompletionStage, BiFunction)}: on a {@code
     * CompletableFuture}, as {@link #thenCombine(CompletableFuture, CompletionStage, BiFunction)};
     * any other stage gets the caller's function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage, which must also complete before the function runs
     * @param function what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Object> thenCombine(
            CompletionStage<Object> receiver,
            CompletionStage<Object> other,
            BiFunction<Object, Object, Object> function) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return thenCombine(future, other, function);
        }
        return receiver.thenCombine(other, function);
    }

    /**
     * Weaves {@code CompletionStage.thenCombineAsync(CompletionStage, BiFunction)}: on a {@code
     * CompletableFuture}, as {@link #thenCombineAsync(CompletableFuture, CompletionStage,
     * BiFunction)}; any other stage gets the caller's function unwrapped, since it may hand it back
     * (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage, which must also complete before the function runs
     * @param function what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Object> thenCombineAsync(
            CompletionStage<Object> receiver,
            CompletionStage<Object> other,
            BiFunction<Object, Object, Object> function) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return thenCombineAsync(future, other, function);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.thenCombineAsync(other, function));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.thenCombineAsync(CompletionStage, BiFunction, Executor)}: on a
     * {@code CompletableFuture}, as {@link #thenCombineAsync(CompletableFuture, CompletionStage,
     * BiFunction, Executor)}; any other stage gets the caller's function unwrapped, since it may
     * hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage, which must also complete before the function runs
     * @param function what runs next
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Object> thenCombineAsync(
            CompletionStage<Object> receiver,
            CompletionStage<Object> other,
            BiFunction<Object, Object, Object> function,
            Executor executor) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return thenCombineAsync(future, other, function, executor);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.thenCombineAsync(other, function, executor));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.thenAcceptBoth(CompletionStage, BiConsumer)}: on a {@code
     * CompletableFuture}, as {@link #thenAcceptBoth(CompletableFuture, CompletionStage,
     * BiConsumer)}; any other stage gets the caller's function unwrapped, since it may hand it back
     * (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage, which must also complete before the function runs
     * @param action what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Void> thenAcceptBoth(
            CompletionStage<Object> receiver,
            CompletionStage<Object> other,
            BiConsumer<Object, Object> action) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return thenAcceptBoth(future, other, action);
        }
        return receiver.thenAcceptBoth(other, action);
    }

    /**
     * Weaves {@code CompletionStage.thenAcceptBothAsync(CompletionStage, BiConsumer)}: on a {@code
     * CompletableFuture}, as {@link #thenAcceptBothAsync(CompletableFuture, CompletionStage,
     * BiConsumer)}; any other stage gets the caller's function unwrapped, since it may hand it back
     * (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage, which must also complete before the function runs
     * @param action what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Void> thenAcceptBothAsync(
            CompletionStage<Object> receiver,
            CompletionStage<Object> other,
            BiConsumer<Object, Object> action) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return thenAcceptBothAsync(future, other, action);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.thenAcceptBothAsync(other, action));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.thenAcceptBothAsync(CompletionStage, BiConsumer, Executor)}: on
     * a {@code CompletableFuture}, as {@link #thenAcceptBothAsync(CompletableFuture,
     * CompletionStage, BiConsumer, Executor)}; any other stage gets the caller's function
     * unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage, which must also complete before the function runs
     * @param action what runs next
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Void> thenAcceptBothAsync(
            CompletionStage<Object> receiver,
            CompletionStage<Object> other,
            BiConsumer<Object, Object> action,
            Executor executor) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return thenAcceptBothAsync(future, other, action, executor);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.thenAcceptBothAsync(other, action, executor));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.runAfterBoth(CompletionStage, Runnable)}: on a {@code
     * CompletableFuture}, as {@link #runAfterBoth(CompletableFuture, CompletionStage, Runnable)};
     * any other stage gets the caller's function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage, which must also complete before the function runs
     * @param action what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Void> runAfterBoth(
            CompletionStage<Object> receiver,
            CompletionStage<Object> other,
            Runnable action) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return runAfterBoth(future, other, action);
        }
        return receiver.runAfterBoth(other, action);
    }

    /**
     * Weaves {@code CompletionStage.runAfterBothAsync(CompletionStage, Runnable)}: on a {@code
     * CompletableFuture}, as {@link #runAfterBothAsync(CompletableFuture, CompletionStage,
     * Runnable)}; any other stage gets the caller's function unwrapped, since it may hand it back
     * (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage, which must also complete before the function runs
     * @param action what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Void> runAfterBothAsync(
            CompletionStage<Object> receiver,
            CompletionStage<Object> other,
            Runnable action) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return runAfterBothAsync(future, other, action);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.runAfterBothAsync(other, action));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.runAfterBothAsync(CompletionStage, Runnable, Executor)}: on a
     * {@code CompletableFuture}, as {@link #runAfterBothAsync(CompletableFuture, CompletionStage,
     * Runnable, Executor)}; any other stage gets the caller's function unwrapped, since it may hand
     * it back (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage, which must also complete before the function runs
     * @param action what runs next
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Void> runAfterBothAsync(
            CompletionStage<Object> receiver,
            CompletionStage<Object> other,
            Runnable action,
            Executor executor) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return runAfterBothAsync(future, other, action, executor);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.runAfterBothAsync(other, action, executor));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.applyToEither(CompletionStage, Function)}: on a {@code
     * CompletableFuture}, as {@link #applyToEither(CompletableFuture, CompletionStage, Function)};
     * any other stage gets the caller's function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage; either one completing runs the function
     * @param function what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Object> applyToEither(
            CompletionStage<Object> receiver,
            CompletionStage<Object> other,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return applyToEither(future, other, function);
        }
        return receiver.applyToEither(other, function);
    }

    /**
     * Weaves {@code CompletionStage.applyToEitherAsync(CompletionStage, Function)}: on a {@code
     * CompletableFuture}, as {@link #applyToEitherAsync(CompletableFuture, CompletionStage,
     * Function)}; any other stage gets the caller's function unwrapped, since it may hand it back
     * (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage; either one completing runs the function
     * @param function what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Object> applyToEitherAsync(
            CompletionStage<Object> receiver,
            CompletionStage<Object> other,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return applyToEitherAsync(future, other, function);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.applyToEitherAsync(other, function));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.applyToEitherAsync(CompletionStage, Function, Executor)}: on a
     * {@code CompletableFuture}, as {@link #applyToEitherAsync(CompletableFuture, CompletionStage,
     * Function, Executor)}; any other stage gets the caller's function unwrapped, since it may hand
     * it back (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage; either one completing runs the function
     * @param function what runs next
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Object> applyToEitherAsync(
            CompletionStage<Object> receiver,
            CompletionStage<Object> other,
            Function<Object, Object> function,
            Executor executor) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return applyToEitherAsync(future, other, function, executor);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.applyToEitherAsync(other, function, executor));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.acceptEither(CompletionStage, Consumer)}: on a {@code
     * CompletableFuture}, as {@link #acceptEither(CompletableFuture, CompletionStage, Consumer)};
     * any other stage gets the caller's function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage; either one completing runs the function
     * @param action what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Void> acceptEither(
            CompletionStage<Object> receiver,
            CompletionStage<Object> other,
            Consumer<Object> action) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return acceptEither(future, other, action);
        }
        return receiver.acceptEither(other, action);
    }

    /**
     * Weaves {@code CompletionStage.acceptEitherAsync(CompletionStage, Consumer)}: on a {@code
     * CompletableFuture}, as {@link #acceptEitherAsync(CompletableFuture, CompletionStage,
     * Consumer)}; any other stage gets the caller's function unwrapped, since it may hand it back
     * (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage; either one completing runs the function
     * @param action what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Void> acceptEitherAsync(
            CompletionStage<Object> receiver,
            CompletionStage<Object> other,
            Consumer<Object> action) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return acceptEitherAsync(future, other, action);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.acceptEitherAsync(other, action));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.acceptEitherAsync(CompletionStage, Consumer, Executor)}: on a
     * {@code CompletableFuture}, as {@link #acceptEitherAsync(CompletableFuture, CompletionStage,
     * Consumer, Executor)}; any other stage gets the caller's function unwrapped, since it may hand
     * it back (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage; either one completing runs the function
     * @param action what runs next
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Void> acceptEitherAsync(
            CompletionStage<Object> receiver,
            CompletionStage<Object> other,
            Consumer<Object> action,
            Executor executor) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return acceptEitherAsync(future, other, action, executor);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.acceptEitherAsync(other, action, executor));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.runAfterEither(CompletionStage, Runnable)}: on a {@code
     * CompletableFuture}, as {@link #runAfterEither(CompletableFuture, CompletionStage, Runnable)};
     * any other stage gets the caller's function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage; either one completing runs the function
     * @param action what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Void> runAfterEither(
            CompletionStage<Object> receiver,
            CompletionStage<Object> other,
            Runnable action) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return runAfterEither(future, other, action);
        }
        return receiver.runAfterEither(other, action);
    }

    /**
     * Weaves {@code CompletionStage.runAfterEitherAsync(CompletionStage, Runnable)}: on a {@code
     * CompletableFuture}, as {@link #runAfterEitherAsync(CompletableFuture, CompletionStage,
     * Runnable)}; any other stage gets the caller's function unwrapped, since it may hand it back
     * (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage; either one completing runs the function
     * @param action what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Void> runAfterEitherAsync(
            CompletionStage<Object> receiver,
            CompletionStage<Object> other,
            Runnable action) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return runAfterEitherAsync(future, other, action);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.runAfterEitherAsync(other, action));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.runAfterEitherAsync(CompletionStage, Runnable, Executor)}: on a
     * {@code CompletableFuture}, as {@link #runAfterEitherAsync(CompletableFuture, CompletionStage,
     * Runnable, Executor)}; any other stage gets the caller's function unwrapped, since it may hand
     * it back (#741).
     *
     * @param receiver the stage the function follows
     * @param other the second stage; either one completing runs the function
     * @param action what runs next
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Void> runAfterEitherAsync(
            CompletionStage<Object> receiver,
            CompletionStage<Object> other,
            Runnable action,
            Executor executor) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return runAfterEitherAsync(future, other, action, executor);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.runAfterEitherAsync(other, action, executor));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.thenCompose(Function)}: on a {@code CompletableFuture}, as
     * {@link #thenCompose(CompletableFuture, Function)}; any other stage gets the caller's function
     * unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    @SuppressWarnings("unchecked") // the function as the stage types it, erased the same
    public static CompletionStage<Object> thenCompose(
            CompletionStage<Object> receiver,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return thenCompose(future, function);
        }
        return receiver.thenCompose(
                (Function<Object, CompletionStage<Object>>) (Function<?, ?>) function);
    }

    /**
     * Weaves {@code CompletionStage.thenComposeAsync(Function)}: on a {@code CompletableFuture}, as
     * {@link #thenComposeAsync(CompletableFuture, Function)}; any other stage gets the caller's
     * function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    @SuppressWarnings("unchecked") // the function as the stage types it, erased the same
    public static CompletionStage<Object> thenComposeAsync(
            CompletionStage<Object> receiver,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return thenComposeAsync(future, function);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.thenComposeAsync(
                    (Function<Object, CompletionStage<Object>>) (Function<?, ?>) function));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.thenComposeAsync(Function, Executor)}: on a {@code
     * CompletableFuture}, as {@link #thenComposeAsync(CompletableFuture, Function, Executor)}; any
     * other stage gets the caller's function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    @SuppressWarnings("unchecked") // the function as the stage types it, erased the same
    public static CompletionStage<Object> thenComposeAsync(
            CompletionStage<Object> receiver,
            Function<Object, Object> function,
            Executor executor) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return thenComposeAsync(future, function, executor);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.thenComposeAsync(
                    (Function<Object, CompletionStage<Object>>) (Function<?, ?>) function, executor));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.whenComplete(BiConsumer)}: on a {@code CompletableFuture}, as
     * {@link #whenComplete(CompletableFuture, BiConsumer)}; any other stage gets the caller's
     * function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param action what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Object> whenComplete(
            CompletionStage<Object> receiver,
            BiConsumer<Object, Object> action) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return whenComplete(future, action);
        }
        return receiver.whenComplete(action);
    }

    /**
     * Weaves {@code CompletionStage.whenCompleteAsync(BiConsumer)}: on a {@code CompletableFuture},
     * as {@link #whenCompleteAsync(CompletableFuture, BiConsumer)}; any other stage gets the
     * caller's function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param action what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Object> whenCompleteAsync(
            CompletionStage<Object> receiver,
            BiConsumer<Object, Object> action) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return whenCompleteAsync(future, action);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.whenCompleteAsync(action));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.whenCompleteAsync(BiConsumer, Executor)}: on a {@code
     * CompletableFuture}, as {@link #whenCompleteAsync(CompletableFuture, BiConsumer, Executor)};
     * any other stage gets the caller's function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param action what runs next
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    public static CompletionStage<Object> whenCompleteAsync(
            CompletionStage<Object> receiver,
            BiConsumer<Object, Object> action,
            Executor executor) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return whenCompleteAsync(future, action, executor);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.whenCompleteAsync(action, executor));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.handle(BiFunction)}: on a {@code CompletableFuture}, as {@link
     * #handle(CompletableFuture, BiFunction)}; any other stage gets the caller's function
     * unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    @SuppressWarnings("unchecked") // the function as the stage types it, erased the same
    public static CompletionStage<Object> handle(
            CompletionStage<Object> receiver,
            BiFunction<Object, Object, Object> function) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return handle(future, function);
        }
        return receiver.handle(
                (BiFunction<Object, Throwable, Object>) (BiFunction<?, ?, ?>) function);
    }

    /**
     * Weaves {@code CompletionStage.handleAsync(BiFunction)}: on a {@code CompletableFuture}, as
     * {@link #handleAsync(CompletableFuture, BiFunction)}; any other stage gets the caller's
     * function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    @SuppressWarnings("unchecked") // the function as the stage types it, erased the same
    public static CompletionStage<Object> handleAsync(
            CompletionStage<Object> receiver,
            BiFunction<Object, Object, Object> function) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return handleAsync(future, function);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.handleAsync(
                    (BiFunction<Object, Throwable, Object>) (BiFunction<?, ?, ?>) function));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.handleAsync(BiFunction, Executor)}: on a {@code
     * CompletableFuture}, as {@link #handleAsync(CompletableFuture, BiFunction, Executor)}; any
     * other stage gets the caller's function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    @SuppressWarnings("unchecked") // the function as the stage types it, erased the same
    public static CompletionStage<Object> handleAsync(
            CompletionStage<Object> receiver,
            BiFunction<Object, Object, Object> function,
            Executor executor) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return handleAsync(future, function, executor);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.handleAsync(
                    (BiFunction<Object, Throwable, Object>) (BiFunction<?, ?, ?>) function, executor));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.exceptionally(Function)}: on a {@code CompletableFuture}, as
     * {@link #exceptionally(CompletableFuture, Function)}; any other stage gets the caller's
     * function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    @SuppressWarnings("unchecked") // the function as the stage types it, erased the same
    public static CompletionStage<Object> exceptionally(
            CompletionStage<Object> receiver,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return exceptionally(future, function);
        }
        return receiver.exceptionally((Function<Throwable, Object>) (Function<?, ?>) function);
    }

    /**
     * Weaves {@code CompletionStage.exceptionallyAsync(Function)}: on a {@code CompletableFuture},
     * as {@link #exceptionallyAsync(CompletableFuture, Function)}; any other stage gets the
     * caller's function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    @SuppressWarnings("unchecked") // the function as the stage types it, erased the same
    public static CompletionStage<Object> exceptionallyAsync(
            CompletionStage<Object> receiver,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return exceptionallyAsync(future, function);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.exceptionallyAsync(
                    (Function<Throwable, Object>) (Function<?, ?>) function));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.exceptionallyAsync(Function, Executor)}: on a {@code
     * CompletableFuture}, as {@link #exceptionallyAsync(CompletableFuture, Function, Executor)};
     * any other stage gets the caller's function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    @SuppressWarnings("unchecked") // the function as the stage types it, erased the same
    public static CompletionStage<Object> exceptionallyAsync(
            CompletionStage<Object> receiver,
            Function<Object, Object> function,
            Executor executor) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return exceptionallyAsync(future, function, executor);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.exceptionallyAsync(
                    (Function<Throwable, Object>) (Function<?, ?>) function, executor));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.exceptionallyCompose(Function)}: on a {@code
     * CompletableFuture}, as {@link #exceptionallyCompose(CompletableFuture, Function)}; any other
     * stage gets the caller's function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    @SuppressWarnings("unchecked") // the function as the stage types it, erased the same
    public static CompletionStage<Object> exceptionallyCompose(
            CompletionStage<Object> receiver,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return exceptionallyCompose(future, function);
        }
        return receiver.exceptionallyCompose(
                (Function<Throwable, CompletionStage<Object>>) (Function<?, ?>) function);
    }

    /**
     * Weaves {@code CompletionStage.exceptionallyComposeAsync(Function)}: on a {@code
     * CompletableFuture}, as {@link #exceptionallyComposeAsync(CompletableFuture, Function)}; any
     * other stage gets the caller's function unwrapped, since it may hand it back (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next
     * @return the stage the caller gets
     * @since 1.12.4
     */
    @SuppressWarnings("unchecked") // the function as the stage types it, erased the same
    public static CompletionStage<Object> exceptionallyComposeAsync(
            CompletionStage<Object> receiver,
            Function<Object, Object> function) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return exceptionallyComposeAsync(future, function);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.exceptionallyComposeAsync(
                    (Function<Throwable, CompletionStage<Object>>) (Function<?, ?>) function));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionStage.exceptionallyComposeAsync(Function, Executor)}: on a {@code
     * CompletableFuture}, as {@link #exceptionallyComposeAsync(CompletableFuture, Function,
     * Executor)}; any other stage gets the caller's function unwrapped, since it may hand it back
     * (#741).
     *
     * @param receiver the stage the function follows
     * @param function what runs next
     * @param executor the executor the function runs on
     * @return the stage the caller gets
     * @since 1.12.4
     */
    @SuppressWarnings("unchecked") // the function as the stage types it, erased the same
    public static CompletionStage<Object> exceptionallyComposeAsync(
            CompletionStage<Object> receiver,
            Function<Object, Object> function,
            Executor executor) {
        ControlledSchedule.point();
        if (receiver instanceof CompletableFuture<Object> future) {
            return exceptionallyComposeAsync(future, function, executor);
        }
        MissedSignalDetector.agentScheduleCalling(); // the JDK's own execute gates nothing (#2105)
        try {
            return answered(receiver.exceptionallyComposeAsync(
                    (Function<Throwable, CompletionStage<Object>>) (Function<?, ?>) function, executor));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.supplyAsync(Supplier)}: the supplier runs as a
     * {@link HandedTask}, so it starts ordered after this call and a join on this thread is
     * ordered after it finished (#741). The wrapper is internal to the future and never seen.
     *
     * @param supplier the value's supplier
     * @return the new future
     * @since 1.12.3
     */
    public static CompletableFuture<Object> supplyAsync(Supplier<Object> supplier) {
        ControlledSchedule.point();
        // The NullPointerException the call itself throws for a missing function.
        HandedTask handed = new HandedTask(Objects.requireNonNull(supplier)).onTheCommonPool();
        MissedSignalDetector.agentScheduleCalling();
        try {
            return answered(Submissions.remember(CompletableFuture.supplyAsync(handed), handed)); // the JDK's own execute gates nothing (#2105)
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.supplyAsync(Supplier, Executor)}, as
     * {@link #supplyAsync(Supplier)}.
     *
     * @param supplier the value's supplier
     * @param executor the executor to run it on
     * @return the new future
     * @since 1.12.3
     */
    @SuppressWarnings("ReferenceEquality") // the common pool, by identity
    public static CompletableFuture<Object> supplyAsync(Supplier<Object> supplier,
                                                        Executor executor) {
        ControlledSchedule.point();
        // The NullPointerException the call itself throws for a missing function.
        HandedTask handed = new HandedTask(Objects.requireNonNull(supplier)).onExecutor(executor);
        if (executor == ForkJoinPool.commonPool()) { // NOPMD CompareObjectsWithEquals - the one pool, by identity
            handed.onTheCommonPool();
        }
        MissedSignalDetector.agentScheduleCalling();
        try {
            PoolHandOff toPool = PoolHandOff.watching(executor);
            if (toPool == null) {
                return answered(Submissions.remember(CompletableFuture.supplyAsync(handed, executor), handed));
            }
            return toPool.gave(answered(Submissions.remember(CompletableFuture.supplyAsync(handed, toPool), handed)));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            // Any throw means the task never ran: a rejection, a null executor, a handler that
            // throws its own exception. Left adopted, its slot stalls the round (#1360).
            handed.abandoned();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.completeAsync(Supplier)}: the supplier runs as a {@link HandedTask}, as a
     * {@link #supplyAsync(Supplier)}'s does, and whoever finds the future done comes after it unless something else
     * made the future done first (#2290). A subclass gets the supplier as it is, since it may override the method.
     *
     * @param receiver the future
     * @param supplier the value's supplier
     * @return the receiver itself
     * @since 1.17.0
     */
    public static CompletableFuture<Object> completeAsync(CompletableFuture<Object> receiver,
                                                          Supplier<Object> supplier) {
        ControlledSchedule.point();
        HandedTask handed = completing(receiver, supplier);
        if (handed != null) {
            handed.onTheCommonPool();
        }
        MissedSignalDetector.agentScheduleCalling();
        try {
            return handedOver(answered(receiver.completeAsync(handed == null ? supplier : handed)), handed);
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            notHandedOver(receiver, handed);
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.completeAsync(Supplier, Executor)}, as
     * {@link #completeAsync(CompletableFuture, Supplier)}.
     *
     * @param receiver the future
     * @param supplier the value's supplier
     * @param executor the executor to run it on
     * @return the receiver itself
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the common pool, by identity
    public static CompletableFuture<Object> completeAsync(CompletableFuture<Object> receiver,
                                                          Supplier<Object> supplier, Executor executor) {
        ControlledSchedule.point();
        HandedTask handed = completing(receiver, supplier);
        if (handed != null) {
            handed.onExecutor(executor);
            if (executor == ForkJoinPool.commonPool()) { // NOPMD CompareObjectsWithEquals - the one pool, by identity
                handed.onTheCommonPool();
            }
        }
        MissedSignalDetector.agentScheduleCalling();
        try {
            return handedOver(answered(receiver.completeAsync(handed == null ? supplier : handed, executor)), handed);
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            notHandedOver(receiver, handed);
            throw e;
        }
    }

    /** Forgets the {@code work} an executor refused, which nothing else keeps. */
    @SuppressWarnings("ReferenceEquality") // this very work
    private static void notHandedOver(CompletableFuture<Object> future, @Nullable HandedTask work) {
        if (work != null && Submissions.peek(future) == work) { // NOPMD CompareObjectsWithEquals - identity
            Submissions.forget(future);
        }
    }

    private static CompletableFuture<Object> handedOver(CompletableFuture<Object> future, @Nullable HandedTask work) {
        if (work != null) {
            work.isBehind(future);
        }
        return future;
    }

    /** {@return {@code supplier} as work that may make {@code receiver} done, or {@code null} to hand it over as it is} */
    private static @Nullable HandedTask completing(CompletableFuture<Object> receiver,
                                                   @Nullable Supplier<Object> supplier) {
        if (supplier == null || receiver.getClass() != CompletableFuture.class) {
            return null;
        }
        HandedTask handed = HandedTask.outsideTheRound(supplier);
        FinishedFutures.mayBeDoneBy(receiver, handed);
        return handed;
    }

    /**
     * Weaves {@code CompletableFuture.allOf}: a join on what it returns observes every child (see
     * {@link HandedAll}).
     *
     * @param children the futures to wait for
     * @return the future that completes when they all have
     * @since 1.14.1
     */
    public static CompletableFuture<Void> allOf(CompletableFuture<?>[] children) {
        ControlledSchedule.point();
        CompletableFuture<Void> all = CompletableFuture.allOf(children);
        return Submissions.remember(all, new HandedAll(children));
    }

    /**
     * Weaves {@code CompletableFuture.anyOf}: a join on what it returns observes the children
     * that have completed by then, the one that completed it among them (see {@link HandedAll}).
     *
     * @param children the futures, the first of which to complete completes the result
     * @return the future that completes when one of them has
     * @since 1.14.3
     */
    public static CompletableFuture<Object> anyOf(CompletableFuture<?>[] children) {
        ControlledSchedule.point();
        CompletableFuture<Object> any = CompletableFuture.anyOf(children);
        return Submissions.remember(any, new HandedAll(children, true));
    }

    /**
     * Weaves {@code CompletableFuture.copy()}: the copy completes when the receiver does, so a
     * join on it observes the receiver and the work behind it.
     *
     * @param receiver the future copied
     * @return a new future that completes with the receiver's result, remembered on this thread
     * @since 1.14.3
     */
    public static CompletableFuture<Object> copy(CompletableFuture<Object> receiver) {
        ControlledSchedule.point();
        CompletableFuture<Object> copy = receiver.copy();
        return JDK_COPIES.get(receiver.getClass()) ? copied(receiver, copy) : copy;
    }

    /**
     * Weaves {@code CompletableFuture.minimalCompletionStage()}, a {@link #copy} that answers for no more than a
     * {@code CompletionStage} does: a stage registered on it runs after what completed the receiver.
     *
     * @param receiver the future copied
     * @return a new stage that completes with the receiver's result, remembered on this thread
     * @since 1.17.0
     */
    public static CompletionStage<Object> minimalCompletionStage(CompletableFuture<Object> receiver) {
        ControlledSchedule.point();
        CompletionStage<Object> copy = receiver.minimalCompletionStage();
        return JDK_COPIES.get(receiver.getClass()) ? copied(receiver, copy) : copy;
    }

    /** Per future class: whether the copies it makes are the JDK's, which complete when the original does. */
    private static final ClassValue<Boolean> JDK_COPIES = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("copy").getDeclaringClass() == CompletableFuture.class
                        && type.getMethod("minimalCompletionStage").getDeclaringClass() == CompletableFuture.class;
            } catch (NoSuchMethodException | RuntimeException | LinkageError unreadable) { // NOPMD - not known to be
                return false;
            }
        }
    };

    /**
     * Weaves {@code CompletionStage.toCompletableFuture()}. A {@code CompletableFuture} returns itself. A
     * minimal stage, what {@code completedStage} gives and whatever is derived from one, returns a
     * {@link #copy}. What a stage class of somebody else's returns is theirs to know.
     *
     * @param receiver the stage
     * @return what its {@code toCompletableFuture} returned
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the very object converted, not an equal one
    public static CompletableFuture<Object> toCompletableFuture(CompletionStage<Object> receiver) {
        ControlledSchedule.point();
        CompletableFuture<Object> converted = receiver.toCompletableFuture();
        return converted != receiver && FinishedFutures.isWaitedForItself(receiver) // NOPMD CompareObjectsWithEquals - identity
                ? copied((CompletableFuture<Object>) receiver, converted) : converted;
    }

    private static <S extends CompletionStage<Object>> S copied(CompletableFuture<Object> original, S copy) {
        return Submissions.remember(copy, new HandedAll(new CompletableFuture<?>[] {original}));
    }

    /**
     * Weaves {@code CompletableFuture.orTimeout(long, TimeUnit)}: when a woven submission on this
     * thread made the future, its task gets a deadline, so a write it makes to state it was handed
     * after the timeout fired is reported on {@code DEADLINE_OUTLIVED_MUTATION} (#2186).
     *
     * @param receiver the future to bound
     * @param timeout  how long before it completes with a {@code TimeoutException}
     * @param unit     the unit of {@code timeout}
     * @return what {@code orTimeout} returns, the receiver itself
     * @since 1.16.0
     */
    public static CompletableFuture<Object> orTimeout(CompletableFuture<Object> receiver, long timeout,
                                                      TimeUnit unit) {
        ControlledSchedule.point();
        CompletableFuture<Object> bounded = receiver.orTimeout(timeout, unit);
        AgentDeadlineHooks.bound(bounded, false);
        return bounded;
    }

    /**
     * Weaves {@code CompletableFuture.completeOnTimeout(Object, long, TimeUnit)}, as
     * {@link #orTimeout}: the substituted value cannot be told from the task's own, so the deadline
     * counts as passed once the future is done while its task still runs (#2186).
     *
     * @param receiver the future to bound
     * @param value    the value it completes with on timeout
     * @param timeout  how long before it does
     * @param unit     the unit of {@code timeout}
     * @return what {@code completeOnTimeout} returns, the receiver itself
     * @since 1.16.0
     */
    public static CompletableFuture<Object> completeOnTimeout(CompletableFuture<Object> receiver,
                                                              @Nullable Object value, long timeout,
                                                              TimeUnit unit) {
        ControlledSchedule.point();
        CompletableFuture<Object> bounded = receiver.completeOnTimeout(value, timeout, unit);
        AgentDeadlineHooks.bound(bounded, true);
        return bounded;
    }

    /**
     * Weaves {@code Future.isDone()}: a {@code true} answer read the completion, the read a get
     * would have made, so the caller is ordered after the task as after a returned get. A
     * {@code false} answer orders nothing. The work stays remembered for a later get.
     *
     * @param receiver the future asked
     * @return whether it has completed
     * @since 1.14.3
     */
    public static boolean isDone(Future<?> receiver) {
        // A point: a loop polling this under a controlled schedule has to let the task run.
        ControlledSchedule.point();
        return seen(receiver, receiver.isDone());
    }

    /**
     * Weaves {@code Future.isCancelled()}, as {@link #isDone}.
     *
     * @param receiver the future asked
     * @return whether it was cancelled
     * @since 1.17.0
     */
    public static boolean isCancelled(Future<?> receiver) {
        ControlledSchedule.point();
        return seen(receiver, receiver.isCancelled());
    }

    /**
     * Weaves {@code CompletableFuture.isCompletedExceptionally()}, as {@link #isDone}.
     *
     * @param receiver the future asked
     * @return whether it completed with an exception
     * @since 1.17.0
     */
    public static boolean isCompletedExceptionally(CompletableFuture<?> receiver) {
        ControlledSchedule.point();
        return seen(receiver, receiver.isCompletedExceptionally());
    }

    /**
     * Weaves {@code Future.state()}, as {@link #isDone}: any answer but {@code RUNNING} read the completion.
     *
     * @param receiver the future asked
     * @return its state
     * @since 1.17.0
     */
    public static Future.State state(Future<?> receiver) {
        ControlledSchedule.point();
        Future.State state = receiver.state();
        seen(receiver, state != Future.State.RUNNING);
        return state;
    }

    /**
     * Weaves {@code Future.resultNow()}: a call that returned read the completion, as a {@link #get} would.
     *
     * @param receiver the future
     * @return its value
     * @since 1.17.0
     */
    public static @Nullable Object resultNow(Future<Object> receiver) {
        ControlledSchedule.point();
        Object value = receiver.resultNow();
        completionObserved(receiver);
        return value;
    }

    /**
     * Weaves {@code Future.exceptionNow()}, as {@link #resultNow}.
     *
     * @param receiver the future
     * @return the exception its task failed with
     * @since 1.17.0
     */
    public static Throwable exceptionNow(Future<?> receiver) {
        ControlledSchedule.point();
        Throwable failure = receiver.exceptionNow();
        completionObserved(receiver);
        failureRead(receiver);
        return failure;
    }

    /**
     * Weaves {@code CompletableFuture.getNow(Object)}: a call that returned something other than
     * {@code valueIfAbsent}, or threw what the future failed with, read the completion, as a {@link #join} would.
     * One that returned {@code valueIfAbsent} did if the future was done before, which a class with an
     * {@code isDone} of its own is not asked.
     *
     * @param receiver      the future
     * @param valueIfAbsent what to return while it is not done
     * @return its value, or {@code valueIfAbsent}
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the very object handed in, not an equal one
    public static @Nullable Object getNow(CompletableFuture<Object> receiver, @Nullable Object valueIfAbsent) {
        ControlledSchedule.point();
        boolean done = FinishedFutures.isKnownDone(receiver);
        Object value;
        try {
            value = receiver.getNow(valueIfAbsent);
        } catch (CompletionException failed) {
            completionObserved(receiver);
            throw failed;
        } catch (CancellationException cancelled) {
            cancellationObserved(receiver);
            throw cancelled;
        }
        seen(receiver, done || value != valueIfAbsent); // NOPMD CompareObjectsWithEquals - identity
        return value;
    }

    /**
     * Orders the calling thread after {@code future} when a poll found it {@code done}, {@return {@code done}} The
     * work stays remembered for a later get.
     */
    private static boolean seen(Future<?> future, boolean done) {
        if (done) {
            observed(future, Submissions.peek(future));
        }
        return done;
    }

    /**
     * Weaves {@code Future.cancel(boolean)}: whoever finds the future cancelled is ordered after what this
     * thread did before the call, as after a {@link #complete}, and after nothing its task did (#2288). One that
     * found it done already publishes nothing, although the JDK answers {@code true} again for a cancelled one. Two
     * that race to cancel a {@code CompletableFuture} are both told {@code true}, and both publish.
     *
     * @param receiver              the future
     * @param mayInterruptIfRunning whether to interrupt the thread running its task
     * @return what the future's own {@code cancel} answered
     * @since 1.17.0
     */
    public static boolean cancel(Future<?> receiver, boolean mayInterruptIfRunning) {
        ControlledSchedule.point();
        Completion completion = Completion.of(receiver, null);
        boolean cancelled = false;
        try {
            cancelled = receiver.cancel(mayInterruptIfRunning);
        } finally {
            completion.returned(cancelled);
        }
        if (cancelled && FinishedFutures.isCancelled(receiver)
                && Submissions.forget(receiver) instanceof HandedTask handed) {
            // The future dropped its task, which may hold what it likes, and so does this thread. Had it not started,
            // it never will: a later wait, which would have told the schedule so (#1514), finds nothing to tell.
            handed.abandoned();
        }
        return cancelled || foundDone(receiver);
    }

    /**
     * Weaves {@code CompletableFuture.runAsync(Runnable)}, as {@link #supplyAsync(Supplier)}.
     *
     * @param task the work to run asynchronously, not null; it is wrapped, so its start is ordered
     *             after this call
     * @return the new future
     * @since 1.12.3
     */
    public static CompletableFuture<Void> runAsync(Runnable task) {
        ControlledSchedule.point();
        // The NullPointerException the call itself throws for a missing function.
        HandedTask handed = new HandedTask(Objects.requireNonNull(task)).onTheCommonPool();
        MissedSignalDetector.agentScheduleCalling();
        try {
            return answered(Submissions.remember(CompletableFuture.runAsync(handed), handed)); // the JDK's own execute gates nothing (#2105)
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletableFuture.runAsync(Runnable, Executor)}, as
     * {@link #supplyAsync(Supplier)}.
     *
     * @param task     the work to run on {@code executor}, not null; it is wrapped, so its start is
     *                 ordered after this call
     * @param executor the executor to run it on
     * @return the new future
     * @since 1.12.3
     */
    @SuppressWarnings("ReferenceEquality") // the common pool, by identity
    public static CompletableFuture<Void> runAsync(Runnable task, Executor executor) {
        ControlledSchedule.point();
        // The NullPointerException the call itself throws for a missing function.
        HandedTask handed = new HandedTask(Objects.requireNonNull(task)).onExecutor(executor);
        if (executor == ForkJoinPool.commonPool()) { // NOPMD CompareObjectsWithEquals - the one pool, by identity
            handed.onTheCommonPool();
        }
        MissedSignalDetector.agentScheduleCalling();
        try {
            PoolHandOff toPool = PoolHandOff.watching(executor);
            if (toPool == null) {
                return answered(Submissions.remember(CompletableFuture.runAsync(handed, executor), handed));
            }
            return toPool.gave(answered(Submissions.remember(CompletableFuture.runAsync(handed, toPool), handed)));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            // Any throw means the task never ran: a rejection, a null executor, a handler that
            // throws its own exception. Left adopted, its slot stalls the round (#1360).
            handed.abandoned();
            throw e;
        }
    }

    /**
     * Stands in for the {@code POP} after a woven {@code supplyAsync} or {@code runAsync} whose
     * future the caller never kept. Nothing can join, get or handle that future afterwards, so the
     * detector judges it at analysis by whether its task failed.
     *
     * @param future the future the caller discarded
     * @since 1.13.2
     */
    public static void asyncResultDiscarded(CompletableFuture<?> future) {
        asyncResultDiscarded(future, null);
    }

    /**
     * Stands in for the {@code POP}, as {@link #asyncResultDiscarded(CompletableFuture)}, with the place of the call (#1828).
     *
     * @param future   the future the caller discarded
     * @param callSite where the call is, as the agent wove it
     * @since 1.17.0
     */
    public static void asyncResultDiscarded(CompletableFuture<?> future, @Nullable String callSite) {
        ControlledSchedule.point();
        CompletableFutureExceptionDetector detector =
                AsyncTestContext.currentCompletableFutureExceptionDetector();
        if (detector != null) {
            detector.recordDiscarded(future, Thread.currentThread(),
                    "CompletableFuture.supplyAsync or runAsync", callSite);
        }
        letGo(future);
    }

    /** A future nobody can wait for: that its pool drops the task is then no finding (#2232). */
    private static void letGo(Future<?> future) {
        DiscardedTaskFutureDetector detector = AsyncTestContext.currentDiscardedTaskFutureDetector();
        if (detector != null) {
            detector.recordResultDropped(future);
        }
    }

    /** A wait for a future not yet done, which its pool may never run (#2232). */
    private static void awaitedFromAPool(Future<?> future) {
        DiscardedTaskFutureDetector detector = AsyncTestContext.currentDiscardedTaskFutureDetector();
        if (detector != null) {
            detector.recordWait(future);
        }
    }

    /** {@return the pool {@code executor} is, or forwards to, or {@code null}} */
    private static @Nullable ThreadPoolExecutor threadPool(Executor executor) {
        Executor pool = executor instanceof ThreadPoolExecutor ? executor : delegate(executor);
        return pool instanceof ThreadPoolExecutor threads ? threads : null;
    }

    /**
     * Weaves {@code Cleaner.register(Object, Runnable)} (#2233). While a run hears
     * {@link BlockingCleanerActionDetector} the action is registered inside one that marks it while it
     * runs. The thread running it is not attributed to the run, so no other detector hears it.
     *
     * @param receiver the cleaner
     * @param object   the object whose collection starts the action
     * @param action   what to run; a missing one is left for {@code register} to reject
     * @return what the cleaner returned
     * @since 1.17.0
     */
    public static Cleaner.Cleanable cleanerRegister(Cleaner receiver, Object object, Runnable action) {
        ControlledSchedule.point();
        BlockingCleanerActionDetector detector = AsyncTestContext.currentBlockingCleanerActionDetector();
        return receiver.register(object, detector == null || action == null ? action : detector.watch(action));
    }

    /** Lets the run's {@link UnreachableMaxPoolSizeDetector} look at a pool that has just taken a task (#2234). */
    private static void taskTaken(Executor receiver) {
        UnreachableMaxPoolSizeDetector detector = AsyncTestContext.currentUnreachableMaxPoolSizeDetector();
        if (detector != null) {
            detector.recordTaskSubmitted(threadPool(receiver), null);
        }
    }

    /** Hands a future {@code submit} just returned to the run's {@link DiscardedTaskFutureDetector}, and returns it. */
    private static <F extends Future<?>> F followed(ExecutorService receiver, F future) {
        DiscardedTaskFutureDetector detector = AsyncTestContext.currentDiscardedTaskFutureDetector();
        if (detector != null) {
            detector.recordSubmitted(threadPool(receiver), future, null);
        }
        taskTaken(receiver);
        return future;
    }

    /**
     * Stands in for a pool in one {@code supplyAsync} or {@code runAsync}, to learn the task the
     * future puts in the pool's queue, which is neither the future nor the caller's function (#2232).
     * The future does not keep its executor, so nothing else sees this one.
     */
    private static final class PoolHandOff implements Executor {
        private final @Nullable DiscardedTaskFutureDetector detector;
        private final ThreadPoolExecutor pool;
        private final Executor executor;
        private @Nullable Runnable queued;

        private PoolHandOff(@Nullable DiscardedTaskFutureDetector detector, ThreadPoolExecutor pool, Executor executor) {
            this.detector = detector;
            this.pool = pool;
            this.executor = executor;
        }

        /** {@return a stand-in for {@code executor}, or {@code null} when no run listens or it is no thread pool} */
        static @Nullable PoolHandOff watching(@Nullable Executor executor) {
            DiscardedTaskFutureDetector detector = AsyncTestContext.currentDiscardedTaskFutureDetector();
            if (executor == null
                    || (detector == null && AsyncTestContext.currentUnreachableMaxPoolSizeDetector() == null)) {
                return null;
            }
            ThreadPoolExecutor pool = threadPool(executor);
            return pool == null ? null : new PoolHandOff(detector, pool, executor);
        }

        @Override
        public void execute(Runnable task) {
            queued = task;
            executor.execute(task);
        }

        <F extends Future<?>> F gave(F future) {
            if (detector != null) {
                detector.recordObservedSubmitted(pool, queued, future);
            }
            taskTaken(pool);
            return future;
        }
    }

    /**
     * The common-pool task the calling thread is running, for the blocking detector, while it
     * runs; unset everywhere else.
     */
    static final ThreadLocal<HandedTask> COMMON_POOL_TASK = new ThreadLocal<>();

    /**
     * Hands a call that is about to block the calling thread to the two detectors that judge a
     * block by where it happens: inside a {@code CompletableFuture} callback, and inside a task on
     * the common {@code ForkJoinPool}.
     *
     * <p>Called only when the call will block, never for a join of a future already complete:
     * {@code allOf(a, b).thenApply(v -> a.join() + b.join())} joins two finished futures inside a
     * callback, which is the documented way to combine results and blocks nothing.
     *
     * @param callType the blocking API, as the report names it
     * @param managed  whether the JDK compensates a {@code ForkJoinPool} for it, as
     *                 {@code CompletableFuture.join} and {@code get} do through
     *                 {@code ForkJoinPool.managedBlock}: such a call does not starve the pool, so
     *                 only the callback detector hears it
     */
    static void blocking(String callType, boolean managed) {
        // A callback the agent saw dispatched under a lock blocked here (#2184): one read outside one.
        AlienCallUnderLockDetector.wovenBlocking(callType);
        BlockingCleanerActionDetector.wovenBlocking(callType); // on a Cleaner's own thread (#2233)
        Thread thread = Thread.currentThread();
        BlockingOnNonBlockingThreadDetector nonBlocking =
                AsyncTestContext.currentBlockingOnNonBlockingThreadDetector();
        if (nonBlocking != null) {
            // Managed or not: a join of a CompletableFuture stalls an event loop all the same (#991).
            nonBlocking.recordBlockingCall(callType, thread);
        }
        CompletableFutureBlockingCallbackDetector callbacks =
                AsyncTestContext.currentCfBlockingCallbackDetector();
        if (callbacks != null) {
            callbacks.recordBlockingCall(thread, callType);
        }
        if (managed) {
            return;
        }
        HandedTask task = COMMON_POOL_TASK.get();
        if (task != null) {
            CompletableFutureCommonPoolBlockingDetector pool =
                    AsyncTestContext.currentCfCommonPoolBlockingDetector();
            if (pool != null) {
                pool.recordBlockingCall(task, thread, callType);
            }
        }
    }

    /**
     * Inserted by the agent's {@code RunBlockingWeaver} before each call of a Kotlin
     * {@code runBlocking} (#1007). It substitutes nothing and takes nothing off the stack: the call
     * that follows it is the original, made unchanged.
     *
     * <p>Only {@code BlockingOnNonBlockingThreadDetector} hears it, which reports it on a coroutine
     * dispatcher worker or a thread that must not block; the thread is the caller's, so a
     * {@code runBlocking} on an ordinary thread, its intended use, reports nothing. On a run's thread
     * it also remembers that thread as blocked for the run, so a {@code runBlocking} whose body is
     * dispatched to a shared kotlinx worker lends that worker the run (#2202).
     *
     * @since 1.14.0
     */
    public static void runBlockingEntered() {
        ControlledSchedule.point();
        AsyncTestContext context = AsyncTestContext.agentContext();
        if (context != null) {
            AgentCoroutineHooks.blockingIn(context); // its body may step only on shared workers (#2202 review)
        }
        BlockingOnNonBlockingThreadDetector nonBlocking =
                AsyncTestContext.currentBlockingOnNonBlockingThreadDetector();
        if (nonBlocking != null) {
            nonBlocking.recordRunBlocking(Thread.currentThread());
        }
    }

    /**
     * Weaves {@code kotlinx.coroutines.sync.Mutex.lock(owner, continuation)}, the call
     * {@code mutex.withLock(owner) { }} and {@code mutex.lock(owner)} compile to (#1007). Around the
     * lock, {@code KotlinMutexReentrancyDetector} learns who holds the mutex and hears a lock that
     * waits for its own coroutine.
     *
     * <p>While a run hears it, a call with no owner is made with a fresh owner token instead, so the
     * mutex itself can later say whether this lock still holds it (#1221). kotlinx compares owners
     * by identity and the token matches nothing else, so the lock, an {@code unlock(null)} and a
     * {@code tryLock} behave exactly as with no owner. The caller's {@code Job} is recorded with the
     * owner, and a call that waits while the caller, or a coroutine suspended until the caller's
     * {@code withContext}, {@code coroutineScope} or {@code withTimeout} block completes, holds the
     * mutex is the finding: that wait ends only with an unlock the waiting coroutine itself has to
     * make. The Kotlin types in the real descriptor are not on the library's class path, so the
     * hook takes {@code Object}s and calls through a handle bound to the receiver's own kotlinx.
     *
     * @param mutex        the receiver
     * @param owner        the owner token, or {@code null}
     * @param continuation the calling coroutine's continuation
     * @return what {@code lock} returned: {@code Unit}, or {@code COROUTINE_SUSPENDED}
     * @since 1.14.2
     */
    public static Object kotlinMutexLock(Object mutex, Object owner, Object continuation) {
        ControlledSchedule.point();
        KotlinMutexes.Binding binding = KotlinMutexes.of(mutex);
        KotlinMutexes.LockWatch watch = KotlinMutexes.LockWatch.before(
                AsyncTestContext.currentKotlinMutexReentrancyDetector(), mutex, owner, continuation, binding);
        Object result;
        try {
            result = binding.lock.invokeExact(mutex, watch == null ? owner : watch.owner, continuation);
        } catch (Throwable t) {
            KotlinMutexes.LockWatch.threw(watch);
            throw KotlinMutexes.rethrow(t);
        }
        KotlinMutexes.LockWatch.returned(watch, result);
        return result;
    }

    /**
     * Weaves {@code Mutex.lock$default}, the call a bare {@code mutex.lock()} compiles to, as
     * {@link #kotlinMutexLock}. The bridge only fills in the defaulted owner, {@code null}, and calls
     * {@code lock}, so while a run hears the call it is made as {@code lock} directly, with the owner
     * token; otherwise the bridge is called unchanged.
     *
     * @param mutex        the receiver
     * @param owner        the owner token as passed, ignored by kotlinx where {@code mask} omits it
     * @param continuation the calling coroutine's continuation
     * @param mask         which parameters the call site left to their defaults
     * @param marker       always {@code null} from a compiled call site
     * @return what {@code lock} returned
     * @since 1.14.2
     */
    public static Object kotlinMutexLockDefault(Object mutex, Object owner, Object continuation, int mask,
                                                Object marker) {
        ControlledSchedule.point();
        KotlinMutexes.Binding binding = KotlinMutexes.of(mutex);
        // A non-null marker makes the bridge throw: that call goes through it untouched.
        KotlinMutexes.LockWatch watch = marker != null ? null
                : KotlinMutexes.LockWatch.before(AsyncTestContext.currentKotlinMutexReentrancyDetector(),
                        mutex, (mask & 1) != 0 ? null : owner, continuation, binding);
        Object result;
        try {
            result = watch == null
                    ? binding.lockDefault.invokeExact(mutex, owner, continuation, mask, marker)
                    : binding.lock.invokeExact(mutex, watch.owner, continuation);
        } catch (Throwable t) {
            KotlinMutexes.LockWatch.threw(watch);
            throw KotlinMutexes.rethrow(t);
        }
        KotlinMutexes.LockWatch.returned(watch, result);
        return result;
    }

    /**
     * Weaves {@code Mutex.unlock(owner)}, a schedule point; the unlock is made unchanged. Nothing is
     * recorded: whether a lock still holds the mutex is asked of the mutex itself, so an unlock the
     * agent sees and one it does not end a hold alike (#1221).
     *
     * @param mutex the receiver
     * @param owner the owner token, or {@code null}
     * @since 1.14.2
     */
    public static void kotlinMutexUnlock(Object mutex, Object owner) {
        ControlledSchedule.point();
        KotlinMutexes.Binding binding = KotlinMutexes.of(mutex);
        try {
            binding.unlock.invokeExact(mutex, owner);
        } catch (Throwable t) {
            throw KotlinMutexes.rethrow(t);
        }
    }

    /**
     * Weaves {@code Mutex.unlock$default}, as {@link #kotlinMutexUnlock}.
     *
     * @param mutex  the receiver
     * @param owner  the owner token as passed
     * @param mask   which parameters the call site left to their defaults
     * @param marker always {@code null} from a compiled call site
     * @since 1.14.2
     */
    public static void kotlinMutexUnlockDefault(Object mutex, Object owner, int mask, Object marker) {
        ControlledSchedule.point();
        KotlinMutexes.Binding binding = KotlinMutexes.of(mutex);
        try {
            binding.unlockDefault.invokeExact(mutex, owner, mask, marker);
        } catch (Throwable t) {
            throw KotlinMutexes.rethrow(t);
        }
    }

    /**
     * Weaves {@code Mutex.tryLock(owner)} for an agent older than {@link #kotlinMutexTryLockIn},
     * which passes no continuation: a schedule point, and the call is made unchanged. The coroutine
     * that took the mutex cannot be named, so nothing is recorded and no lock is judged against it.
     *
     * @param mutex the receiver
     * @param owner the owner token, or {@code null}
     * @return whether the mutex was taken
     * @since 1.14.2
     */
    public static boolean kotlinMutexTryLock(Object mutex, Object owner) {
        ControlledSchedule.point();
        KotlinMutexes.Binding binding = KotlinMutexes.of(mutex);
        try {
            return (boolean) binding.tryLock.invokeExact(mutex, owner);
        } catch (Throwable t) {
            throw KotlinMutexes.rethrow(t);
        }
    }

    /**
     * Weaves {@code Mutex.tryLock$default}, as {@link #kotlinMutexTryLock}.
     *
     * @param mutex  the receiver
     * @param owner  the owner token as passed
     * @param mask   which parameters the call site left to their defaults
     * @param marker always {@code null} from a compiled call site
     * @return whether the mutex was taken
     * @since 1.14.2
     */
    public static boolean kotlinMutexTryLockDefault(Object mutex, Object owner, int mask, Object marker) {
        ControlledSchedule.point();
        KotlinMutexes.Binding binding = KotlinMutexes.of(mutex);
        try {
            return (boolean) binding.tryLockDefault.invokeExact(mutex, owner, mask, marker);
        } catch (Throwable t) {
            throw KotlinMutexes.rethrow(t);
        }
    }

    /**
     * Weaves {@code Mutex.tryLock(owner)} where the agent could name the calling coroutine (#1220):
     * {@code continuation} is the one of the suspend function or lambda the call is made in, which
     * the agent passes because {@code tryLock} itself takes none, or {@code null} where it found
     * none. While a run hears the call and the continuation names a {@code Job}, a call with no
     * owner is made with a fresh owner token, as {@link #kotlinMutexLock} does, and a mutex it takes
     * is recorded as held by that {@code Job}, so a later {@code lock} by the same coroutine that
     * waits for it is reported. A {@code tryLock} that finds the mutex taken records nothing and
     * never waits, so it is never itself the finding.
     *
     * @param mutex        the receiver
     * @param owner        the owner token, or {@code null}
     * @param continuation the enclosing coroutine's continuation, or {@code null}
     * @return whether the mutex was taken
     * @since 1.14.2
     */
    public static boolean kotlinMutexTryLockIn(Object mutex, Object owner, @Nullable Object continuation) {
        ControlledSchedule.point();
        KotlinMutexes.Binding binding = KotlinMutexes.of(mutex);
        KotlinMutexes.TryLockWatch watch = KotlinMutexes.TryLockWatch.before(
                AsyncTestContext.currentKotlinMutexReentrancyDetector(), mutex, owner, continuation, binding);
        boolean taken;
        try {
            taken = (boolean) binding.tryLock.invokeExact(mutex, watch == null ? owner : watch.owner);
        } catch (Throwable t) {
            throw KotlinMutexes.rethrow(t);
        }
        KotlinMutexes.TryLockWatch.returned(watch, taken);
        return taken;
    }

    /**
     * Weaves {@code Mutex.tryLock$default}, the call a bare {@code mutex.tryLock()} compiles to, as
     * {@link #kotlinMutexTryLockIn}. While a run hears the call it is made as {@code tryLock}
     * directly, with the owner token; otherwise the bridge is called unchanged.
     *
     * @param mutex        the receiver
     * @param owner        the owner token as passed, ignored by kotlinx where {@code mask} omits it
     * @param mask         which parameters the call site left to their defaults
     * @param marker       always {@code null} from a compiled call site
     * @param continuation the enclosing coroutine's continuation, or {@code null}
     * @return whether the mutex was taken
     * @since 1.14.2
     */
    public static boolean kotlinMutexTryLockDefaultIn(Object mutex, Object owner, int mask, Object marker,
                                                      @Nullable Object continuation) {
        ControlledSchedule.point();
        KotlinMutexes.Binding binding = KotlinMutexes.of(mutex);
        // A non-null marker makes the bridge throw: that call goes through it untouched.
        KotlinMutexes.TryLockWatch watch = marker != null ? null
                : KotlinMutexes.TryLockWatch.before(AsyncTestContext.currentKotlinMutexReentrancyDetector(),
                        mutex, (mask & 1) != 0 ? null : owner, continuation, binding);
        boolean taken;
        try {
            taken = watch == null
                    ? (boolean) binding.tryLockDefault.invokeExact(mutex, owner, mask, marker)
                    : (boolean) binding.tryLock.invokeExact(mutex, watch.owner);
        } catch (Throwable t) {
            throw KotlinMutexes.rethrow(t);
        }
        KotlinMutexes.TryLockWatch.returned(watch, taken);
        return taken;
    }

    /**
     * Weaves {@code SelectBuilder.invoke(clause, block)}, the registration an inlined
     * {@code select { mutex.onLock { } }} compiles to (#1220). {@code continuation} is the one of the
     * suspend function or lambda the {@code select} is written in, which the agent passes, or
     * {@code null} where it found none. While a run hears it and {@code clause} is a mutex's
     * {@code onLock}, the clause is registered with a fresh owner token, as {@link #kotlinMutexLock}
     * makes a lock with no owner, and the token is recorded with the calling coroutine's {@code Job}:
     * the mutex then says, through {@code holdsLock}, whether the clause was selected and still holds
     * it, and a later {@code Mutex.lock} by the same coroutine that waits for it is reported. kotlinx
     * compares owners by identity, so the select and an {@code unlock(null)} behave as with no owner.
     * Every other clause, and every clause while no run hears the call, is registered unchanged.
     * A schedule point, like every substituted call.
     *
     * @param builder      the receiver, the {@code select}'s builder
     * @param clause       the clause, a {@code SelectClause2}
     * @param block        the clause's block
     * @param continuation the enclosing coroutine's continuation, or {@code null}
     * @since 1.14.3
     */
    public static void kotlinSelectInvokeIn(Object builder, Object clause, Object block,
                                            @Nullable Object continuation) {
        ControlledSchedule.point();
        KotlinMutexes.SelectBinding binding = KotlinMutexes.selectOf(builder);
        KotlinMutexes.TryLockWatch watch = KotlinMutexes.onLockWatch(
                AsyncTestContext.currentKotlinMutexReentrancyDetector(), clause, null, continuation, binding);
        try {
            if (watch == null) {
                binding.invoke.invokeExact(builder, clause, block);
            } else {
                binding.invokeWithOwner.invokeExact(builder, clause, watch.owner, block);
            }
        } catch (Throwable t) {
            throw KotlinMutexes.rethrow(t);
        }
        KotlinMutexes.TryLockWatch.registered(watch);
    }

    /**
     * Weaves {@code SelectBuilder.invoke(clause, owner, block)}, the registration an inlined
     * {@code select { mutex.onLock(owner) { } }} compiles to, as {@link #kotlinSelectInvokeIn}; an
     * owner the caller passed is kept, and the mutex is asked about that one (#1220).
     *
     * @param builder      the receiver, the {@code select}'s builder
     * @param clause       the clause, a {@code SelectClause2}
     * @param owner        the clause's parameter: for {@code onLock}, the owner token, or {@code null}
     * @param block        the clause's block
     * @param continuation the enclosing coroutine's continuation, or {@code null}
     * @since 1.14.3
     */
    public static void kotlinSelectInvokeOwnerIn(Object builder, Object clause, Object owner, Object block,
                                                 @Nullable Object continuation) {
        ControlledSchedule.point();
        KotlinMutexes.SelectBinding binding = KotlinMutexes.selectOf(builder);
        KotlinMutexes.TryLockWatch watch = KotlinMutexes.onLockWatch(
                AsyncTestContext.currentKotlinMutexReentrancyDetector(), clause, owner, continuation, binding);
        try {
            binding.invokeWithOwner.invokeExact(builder, clause, watch == null ? owner : watch.owner, block);
        } catch (Throwable t) {
            throw KotlinMutexes.rethrow(t);
        }
        KotlinMutexes.TryLockWatch.registered(watch);
    }

    /** Tells the run's leak detector that someone waits for {@code future}, which is pending (#1735). */
    private static void waitedFor(CompletableFuture<?> future) {
        CompletableFutureCompletionLeakDetector leaks =
                AsyncTestContext.currentCompletableFutureCompletionLeakDetector();
        if (leaks != null) {
            leaks.recordObservedWait(future);
        }
    }

    /** {@link #blocking} for a get of {@code future}, managed when it is a {@code CompletableFuture}. */
    private static void blockingOn(Future<?> future) {
        awaitedFromAPool(future);
        if (future instanceof CompletableFuture<?> completable) {
            waitedFor(completable);
            blocking("CompletableFuture.get", true);
        } else {
            blocking("Future.get", false);
        }
    }

    /**
     * {@return a short name for a callback or task in a report}: the declaring class for a lambda
     * or method reference, whose own class name is a generated one, else the simple class name.
     */
    static String callbackLabel(Object function) {
        String name = function.getClass().getName();
        int lambda = name.indexOf("$$Lambda");
        String owner = lambda >= 0 ? name.substring(0, lambda) : name;
        owner = owner.substring(owner.lastIndexOf('.') + 1);
        return lambda >= 0 ? "lambda in " + owner : owner;
    }

    /**
     * Weaves {@code ExecutorService.submit(Callable)}: submitted to a {@code java.util.concurrent}
     * executor, the task runs as a {@link HandedTask}, so it starts ordered after this call and a
     * get on this thread is ordered after it finished (#741).
     *
     * <p>Only the JDK's own executors get the wrapper, because only there is it invisible: they
     * wrap every submitted task in a future of their own, and nothing a caller can reach returns
     * the task. A user's executor may override {@code newTaskFor} and inspect the task, and a
     * {@code ForkJoinTask} is run differently from any other, so both keep the task as it was.
     *
     * @param receiver the executor
     * @param task     the work submitted, not null; on a JDK executor it is wrapped, so its run is
     *                 ordered after this call and a get after its end
     * @return the task's future
     * @since 1.12.3
     */
    public static Future<Object> submit(ExecutorService receiver, Callable<Object> task) {
        ControlledSchedule.point();
        taskSubmitted(receiver);
        HandedTask handed = null;
        MissedSignalDetector.agentScheduleCalling();
        try {
            if (!wrapsInvisibly(receiver, task)) {
                return followed(receiver, answered(receiver.submit(task))); // a Callable is no drain (#2105)
            }
            handed = new HandedTask(task).onExecutor(receiver);
            return followed(receiver, answered(Submissions.remember(receiver.submit((Callable<Object>) handed), handed)));
        } catch (RejectedExecutionException e) {
            MissedSignalDetector.agentScheduleThrew();
            if (handed != null) {
                handed.abandoned();
            }
            throw rejected(receiver, e);
        } catch (RuntimeException | Error e) {
            // Any other throw means the task never ran (#1360), or ran inline under a caller-runs
            // policy and threw, which already marked its slot done; marking it again is a no-op.
            MissedSignalDetector.agentScheduleThrew();
            if (handed != null) {
                handed.abandoned();
            }
            throw e;
        }
    }

    /**
     * Weaves {@code ExecutorService.submit(Runnable)}, as {@link #submit(ExecutorService, Callable)}.
     * The task may be a work-in-progress drain: a gate is opened before the call, as for
     * {@code execute}, and withdrawn when the call throws (#2105).
     *
     * @param receiver the executor
     * @param task     the work submitted, not null; on a JDK executor it is wrapped, as in the
     *                 {@code Callable} form
     * @return the task's future
     * @since 1.12.3
     */
    public static Future<?> submit(ExecutorService receiver, Runnable task) {
        Object gated = drainScheduled(receiver, task);
        ControlledSchedule.point();
        taskSubmitted(receiver);
        HandedTask handed = null;
        try {
            if (!wrapsInvisibly(receiver, task)) {
                MissedSignalDetector.agentPassUnseen(gated != null ? gated : carried(task));
                return followed(receiver, receiver.submit(task));
            }
            handed = new HandedTask(task).onExecutor(receiver).drains(gated != null ? gated : carried(task));
            return followed(receiver, Submissions.remember(receiver.submit((Runnable) handed), handed));
        } catch (RejectedExecutionException e) {
            if (handed != null) {
                handed.abandoned();
            }
            scheduleRefused(gated);
            throw rejected(receiver, e);
        } catch (RuntimeException | Error e) {
            // Any other throw means the task never ran (#1360), or ran inline under a caller-runs
            // policy and threw, which already marked its slot done; marking it again is a no-op.
            if (handed != null) {
                handed.abandoned();
            }
            scheduleRefused(gated);
            throw e;
        }
    }

    /**
     * Weaves {@code ExecutorService.submit(Runnable, Object)}, as
     * {@link #submit(ExecutorService, Callable)}.
     *
     * @param receiver the executor
     * @param task     the work submitted, not null; on a JDK executor it is wrapped, as in the
     *                 {@code Callable} form
     * @param result   what the future returns
     * @return the task's future
     * @since 1.12.3
     */
    public static Future<Object> submit(ExecutorService receiver, Runnable task,
                                        @Nullable Object result) {
        Object gated = drainScheduled(receiver, task);
        ControlledSchedule.point();
        taskSubmitted(receiver);
        HandedTask handed = null;
        try {
            if (!wrapsInvisibly(receiver, task)) {
                MissedSignalDetector.agentPassUnseen(gated != null ? gated : carried(task));
                return followed(receiver, receiver.submit(task, result));
            }
            handed = new HandedTask(task).onExecutor(receiver).drains(gated != null ? gated : carried(task));
            return followed(receiver, Submissions.remember(receiver.submit((Runnable) handed, result), handed));
        } catch (RejectedExecutionException e) {
            if (handed != null) {
                handed.abandoned();
            }
            scheduleRefused(gated);
            throw rejected(receiver, e);
        } catch (RuntimeException | Error e) {
            // Any other throw means the task never ran (#1360), or ran inline under a caller-runs
            // policy and threw, which already marked its slot done; marking it again is a no-op.
            if (handed != null) {
                handed.abandoned();
            }
            scheduleRefused(gated);
            throw e;
        }
    }

    /**
     * Stands in for the {@code POP} after a woven {@code submit} whose future the caller never
     * kept. Nothing can inspect that future afterwards, so the detector judges it at analysis by
     * whether its task failed.
     *
     * @param future the future the caller discarded
     * @since 1.13.2
     */
    public static void submitResultDiscarded(Future<?> future) {
        discarded(future, "ExecutorService.submit", null);
    }

    /**
     * Stands in for the {@code POP}, as {@link #submitResultDiscarded(Future)}, with the place of the call (#1828).
     *
     * @param future   the future the caller discarded
     * @param callSite where the call is, as the agent wove it
     * @since 1.17.0
     */
    public static void submitResultDiscarded(Future<?> future, @Nullable String callSite) {
        discarded(future, "ExecutorService.submit", callSite);
    }

    /** Hands a future the caller popped after {@code call} to the run's ignored-future detector. */
    private static void discarded(Future<?> future, String call, @Nullable String callSite) {
        ControlledSchedule.point();
        FutureIgnoredDetector detector = AsyncTestContext.currentFutureIgnoredDetector();
        if (detector != null) {
            detector.recordDiscarded(future, Thread.currentThread(), call, callSite);
        }
        letGo(future);
    }

    /**
     * Weaves the one-shot {@code ScheduledExecutorService.schedule(Runnable, long, TimeUnit)}. A
     * delay of 0 or less gates a work-in-progress drain as {@code execute} does; a positive one
     * gates nothing and defers the gate of a drain re-arming its own task (#2105). Made from inside a
     * pass of a followed drain, with a task declared in the drain's class, a delayed schedule is that
     * drain's re-arm whether or not the pass took anything. On the JDK's own
     * {@code ScheduledThreadPoolExecutor} the task runs as a {@link HandedTask}: it is the run's while it runs
     * (#2290), and the pass that a re-arm, or an immediate schedule that opened a gate, starts knows the same
     * gate (#2148). On any other scheduler it is scheduled unchanged. Like a submit,
     * its future is judged only when the caller pops it, which the weaver turns into
     * {@link #scheduleResultDiscarded} (#1281).
     *
     * @param receiver the scheduler
     * @param task     the task; on the JDK's own scheduler it is wrapped, as in {@link #submit(ExecutorService, Callable)}
     * @param delay    the delay before it runs
     * @param unit     the unit of the delay
     * @return the task's future
     * @since 1.14.4
     */
    public static ScheduledFuture<?> schedule(ScheduledExecutorService receiver, Runnable task,
            long delay, TimeUnit unit) {
        // Only an immediate schedule gates a drain (#2105): a delayed drain waits out its delay
        // with nothing on any stack, which the stall rule cannot tell from a drain that was lost.
        // A delayed one still answers the add before it, so no later execute on this thread takes
        // that add for its own, and a drain re-arming itself is not judged before its delay ends.
        Object gated = delay <= 0 ? drainScheduled(receiver, task) : null;
        ControlledSchedule.point();
        Object pass = null;
        Object carried;
        if (delay > 0) {
            MissedSignalDetector.agentScheduleCalling();
            // A re-arm from inside a followed drain's pass carries that drain to the pass it starts,
            // so a pass that backs off before taking anything still defers its own gate (#2148).
            pass = task == null || !MissedSignalDetector.agentHasGates() ? null : runningPassGate();
            carried = task == null ? null : MissedSignalDetector.agentReArmedGate(pass, task);
        } else {
            // The pass an immediate schedule starts knows its gate, as an execute's handed task does.
            carried = gated != null ? gated : carried(task);
        }
        HandedTask handed = scheduled(receiver, task);
        if (handed != null) {
            handed.drains(carried);
        } else if (carried != null) {
            MissedSignalDetector.agentPassUnseen(carried); // (#2156)
        }
        ScheduledFuture<?> future;
        try {
            future = handed == null ? receiver.schedule(task, delay, unit)
                    : Submissions.remember(receiver.schedule((Runnable) handed, delay, unit), handed);
        } catch (RuntimeException | Error e) {
            if (delay > 0) {
                MissedSignalDetector.agentScheduleThrew();
            }
            scheduleRefused(gated);
            throw e;
        }
        if (delay > 0) {
            // Only once the scheduler took the task: a refused one answers no add and defers nothing.
            drainDeferred(task, delay, unit, pass);
        }
        return future;
    }

    /**
     * Weaves the one-shot {@code ScheduledExecutorService.schedule(Callable, long, TimeUnit)}, as
     * {@link #schedule(ScheduledExecutorService, Runnable, long, TimeUnit)} (#1281).
     *
     * @param receiver the scheduler
     * @param task     the task; on the JDK's own scheduler it is wrapped
     * @param delay    the delay before it runs
     * @param unit     the unit of the delay
     * @return the task's future
     * @since 1.14.4
     */
    public static ScheduledFuture<Object> schedule(ScheduledExecutorService receiver,
            Callable<Object> task, long delay, TimeUnit unit) {
        ControlledSchedule.point();
        MissedSignalDetector.agentScheduleCalling();
        HandedTask handed = scheduled(receiver, task);
        try {
            return answered(handed == null ? receiver.schedule(task, delay, unit) // a Callable is no drain (#2105)
                    : Submissions.remember(receiver.schedule((Callable<Object>) handed, delay, unit), handed));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Stands in for the {@code POP} after a woven one-shot {@code schedule}: the caller discarded
     * the future, so nothing can ever read the task's exception, and the ignored-future detector
     * reports it at analysis if the task threw, as for {@link #submitResultDiscarded} (#1281). A
     * task still pending at analysis, such as one delayed past the run's end, draws nothing.
     *
     * @param future the future the caller discarded
     * @since 1.14.4
     */
    public static void scheduleResultDiscarded(ScheduledFuture<?> future) {
        discarded(future, "ScheduledExecutorService.schedule", null);
    }

    /**
     * Stands in for the {@code POP}, as {@link #scheduleResultDiscarded(ScheduledFuture)}, with the place of the call (#1828).
     *
     * @param future   the future the caller discarded
     * @param callSite where the call is, as the agent wove it
     * @since 1.17.0
     */
    public static void scheduleResultDiscarded(ScheduledFuture<?> future, @Nullable String callSite) {
        discarded(future, "ScheduledExecutorService.schedule", callSite);
    }

    /**
     * Weaves {@code ScheduledExecutorService.scheduleAtFixedRate}: on the JDK's own scheduler each
     * run works for the run that scheduled it and comes after the run before it (#2290), and the
     * future is handed to the ignored-future detector, which reports it at analysis if the task
     * threw, since the executor then cancels every later run and nobody reads a periodic task's
     * future (#1254).
     *
     * @param receiver     the scheduler
     * @param task         the periodic task; on the JDK's own scheduler it is wrapped
     * @param initialDelay the delay before the first run
     * @param period       the period between the starts of runs
     * @param unit         the unit of both
     * @return the task's future
     * @since 1.14.3
     */
    public static ScheduledFuture<?> scheduleAtFixedRate(ScheduledExecutorService receiver,
            Runnable task, long initialDelay, long period, TimeUnit unit) {
        return scheduleAtFixedRate(receiver, task, initialDelay, period, unit, null);
    }

    /**
     * Weaves {@code ScheduledExecutorService.scheduleAtFixedRate} with the place of the call (#1828).
     *
     * @param receiver     the scheduler
     * @param task         the periodic task; on the JDK's own scheduler it is wrapped
     * @param initialDelay the delay before the first run
     * @param period       the period between the starts of runs
     * @param unit         the unit of both
     * @param callSite     where the call is, as the agent wove it
     * @return the task's future
     * @since 1.17.0
     */
    public static ScheduledFuture<?> scheduleAtFixedRate(ScheduledExecutorService receiver,
            Runnable task, long initialDelay, long period, TimeUnit unit, @Nullable String callSite) {
        ControlledSchedule.point();
        MissedSignalDetector.agentScheduleCalling();
        ScheduledFuture<?> future;
        try {
            RepeatedTask repeated = repeated(receiver, task);
            future = repeated == null ? receiver.scheduleAtFixedRate(task, initialDelay, period, unit)
                    : repeated.isBehind(receiver.scheduleAtFixedRate(repeated, initialDelay, period, unit));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
        answered(future); // a periodic task is no drain (#2105)
        periodicScheduled(future, "ScheduledExecutorService.scheduleAtFixedRate", callSite);
        return future;
    }

    /**
     * Weaves {@code ScheduledExecutorService.scheduleWithFixedDelay}, as
     * {@link #scheduleAtFixedRate}.
     *
     * @param receiver     the scheduler
     * @param task         the periodic task; on the JDK's own scheduler it is wrapped
     * @param initialDelay the delay before the first run
     * @param delay        the delay between the end of one run and the start of the next
     * @param unit         the unit of both
     * @return the task's future
     * @since 1.14.3
     */
    public static ScheduledFuture<?> scheduleWithFixedDelay(ScheduledExecutorService receiver,
            Runnable task, long initialDelay, long delay, TimeUnit unit) {
        return scheduleWithFixedDelay(receiver, task, initialDelay, delay, unit, null);
    }

    /**
     * Weaves {@code ScheduledExecutorService.scheduleWithFixedDelay} with the place of the call (#1828).
     *
     * @param receiver     the scheduler
     * @param task         the periodic task; on the JDK's own scheduler it is wrapped
     * @param initialDelay the delay before the first run
     * @param delay        the delay between the end of one run and the start of the next
     * @param unit         the unit of both
     * @param callSite     where the call is, as the agent wove it
     * @return the task's future
     * @since 1.17.0
     */
    public static ScheduledFuture<?> scheduleWithFixedDelay(ScheduledExecutorService receiver,
            Runnable task, long initialDelay, long delay, TimeUnit unit, @Nullable String callSite) {
        ControlledSchedule.point();
        MissedSignalDetector.agentScheduleCalling();
        ScheduledFuture<?> future;
        try {
            RepeatedTask repeated = repeated(receiver, task);
            future = repeated == null ? receiver.scheduleWithFixedDelay(task, initialDelay, delay, unit)
                    : repeated.isBehind(receiver.scheduleWithFixedDelay(repeated, initialDelay, delay, unit));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
        answered(future); // a periodic task is no drain (#2105)
        periodicScheduled(future, "ScheduledExecutorService.scheduleWithFixedDelay", callSite);
        return future;
    }

    /** Hands a periodic task's future to the ignored-future detector of the run, if any. */
    private static void periodicScheduled(ScheduledFuture<?> future, String call,
                                          @Nullable String callSite) {
        FutureIgnoredDetector detector = AsyncTestContext.currentFutureIgnoredDetector();
        if (detector != null) {
            detector.recordPeriodic(future, Thread.currentThread(), call, callSite);
        }
    }

    /** Tells the ignored-future detector that a get threw {@code future}'s failure into the body. */
    private static void failureRead(Future<?> future) {
        FutureIgnoredDetector detector = AsyncTestContext.currentFutureIgnoredDetector();
        if (detector != null) {
            detector.recordPeriodicRead(future);
        }
    }

    /** Counts a task handed to {@code executor} for the shutdown detector, which ignores an executor the run did not create. */
    private static void taskSubmitted(Executor executor) {
        if (executor instanceof ExecutorService service) {
            ExecutorShutdownDetector detector = AsyncTestContext.currentExecutorShutdownDetector();
            if (detector != null) {
                detector.recordTaskSubmitted(service);
            }
        }
    }

    /**
     * Declares {@code executor}, just made by a woven {@code Executors} factory, as owned by the
     * run the calling thread works for, and returns it.
     *
     * <p>Ownership is the shutdown detector's whole rule (#387): it reports only an executor it was
     * told the code created, so a pool handed in from outside the run draws nothing. A pool built
     * in a static initializer is not declared either. It is shared by design and lives as long as
     * its class, so the run that happened to load the class is not the one to close it. The stack
     * is walked only here, once per executor made, never on a task's path.
     */
    private static <E extends ExecutorService> E created(E executor) {
        ExecutorShutdownDetector detector = AsyncTestContext.currentExecutorShutdownDetector();
        if (detector != null && !insideAStaticInitializer()) {
            detector.recordExecutorCreated(executor, null);
        }
        return executor;
    }

    /** {@return whether a class initializer is on the calling thread's stack} */
    private static boolean insideAStaticInitializer() {
        return STACK.walk(frames -> frames.anyMatch(f -> "<clinit>".equals(f.getMethodName())));
    }

    private static final StackWalker STACK = StackWalker.getInstance();

    /**
     * Weaves {@code Executors.newFixedThreadPool(int)}: the pool is declared as the run's own.
     *
     * @param threads the number of threads
     * @return the new pool
     * @since 1.13.2
     */
    public static ExecutorService newFixedThreadPool(int threads) {
        ControlledSchedule.point();
        return created(Executors.newFixedThreadPool(threads));
    }

    /**
     * Weaves {@code Executors.newFixedThreadPool(int, ThreadFactory)}, as {@link #newFixedThreadPool(int)}.
     *
     * @param threads the number of threads
     * @param factory the thread factory
     * @return the new pool
     * @since 1.13.2
     */
    public static ExecutorService newFixedThreadPool(int threads, ThreadFactory factory) {
        ControlledSchedule.point();
        return created(Executors.newFixedThreadPool(threads, factory));
    }

    /**
     * Weaves {@code Executors.newCachedThreadPool()}, as {@link #newFixedThreadPool(int)}.
     *
     * @return the new pool
     * @since 1.13.2
     */
    public static ExecutorService newCachedThreadPool() {
        ControlledSchedule.point();
        return created(Executors.newCachedThreadPool());
    }

    /**
     * Weaves {@code Executors.newCachedThreadPool(ThreadFactory)}, as {@link #newFixedThreadPool(int)}.
     *
     * @param factory the thread factory
     * @return the new pool
     * @since 1.13.2
     */
    public static ExecutorService newCachedThreadPool(ThreadFactory factory) {
        ControlledSchedule.point();
        return created(Executors.newCachedThreadPool(factory));
    }

    /**
     * Weaves {@code Executors.newSingleThreadExecutor()}, as {@link #newFixedThreadPool(int)}.
     *
     * @return the new executor
     * @since 1.13.2
     */
    public static ExecutorService newSingleThreadExecutor() {
        ControlledSchedule.point();
        return created(Executors.newSingleThreadExecutor());
    }

    /**
     * Weaves {@code Executors.newSingleThreadExecutor(ThreadFactory)}, as {@link #newFixedThreadPool(int)}.
     *
     * @param factory the thread factory
     * @return the new executor
     * @since 1.13.2
     */
    public static ExecutorService newSingleThreadExecutor(ThreadFactory factory) {
        ControlledSchedule.point();
        return created(Executors.newSingleThreadExecutor(factory));
    }

    /**
     * Weaves {@code Executors.newScheduledThreadPool(int)}, as {@link #newFixedThreadPool(int)}.
     *
     * @param coreThreads the number of threads kept in the pool
     * @return the new pool
     * @since 1.13.2
     */
    public static ScheduledExecutorService newScheduledThreadPool(int coreThreads) {
        ControlledSchedule.point();
        return created(Executors.newScheduledThreadPool(coreThreads));
    }

    /**
     * Weaves {@code Executors.newScheduledThreadPool(int, ThreadFactory)}, as {@link #newFixedThreadPool(int)}.
     *
     * @param coreThreads the number of threads kept in the pool
     * @param factory     the thread factory
     * @return the new pool
     * @since 1.13.2
     */
    public static ScheduledExecutorService newScheduledThreadPool(int coreThreads, ThreadFactory factory) {
        ControlledSchedule.point();
        return created(Executors.newScheduledThreadPool(coreThreads, factory));
    }

    /**
     * Weaves {@code Executors.newSingleThreadScheduledExecutor()}, as {@link #newFixedThreadPool(int)}.
     *
     * @return the new executor
     * @since 1.13.2
     */
    public static ScheduledExecutorService newSingleThreadScheduledExecutor() {
        ControlledSchedule.point();
        return created(Executors.newSingleThreadScheduledExecutor());
    }

    /**
     * Weaves {@code Executors.newSingleThreadScheduledExecutor(ThreadFactory)}, as {@link #newFixedThreadPool(int)}.
     *
     * @param factory the thread factory
     * @return the new executor
     * @since 1.13.2
     */
    public static ScheduledExecutorService newSingleThreadScheduledExecutor(ThreadFactory factory) {
        ControlledSchedule.point();
        return created(Executors.newSingleThreadScheduledExecutor(factory));
    }

    /**
     * Weaves {@code Executors.newWorkStealingPool()}, as {@link #newFixedThreadPool(int)}.
     *
     * @return the new pool
     * @since 1.13.2
     */
    public static ExecutorService newWorkStealingPool() {
        ControlledSchedule.point();
        return created(Executors.newWorkStealingPool());
    }

    /**
     * Weaves {@code Executors.newWorkStealingPool(int)}, as {@link #newFixedThreadPool(int)}.
     *
     * @param parallelism the targeted parallelism level
     * @return the new pool
     * @since 1.13.2
     */
    public static ExecutorService newWorkStealingPool(int parallelism) {
        ControlledSchedule.point();
        return created(Executors.newWorkStealingPool(parallelism));
    }

    /**
     * Weaves {@code Executors.newVirtualThreadPerTaskExecutor()}, as {@link #newFixedThreadPool(int)}.
     *
     * @return the new executor
     * @since 1.13.2
     */
    public static ExecutorService newVirtualThreadPerTaskExecutor() {
        ControlledSchedule.point();
        return created(Executors.newVirtualThreadPerTaskExecutor());
    }

    /**
     * Weaves {@code Executors.newThreadPerTaskExecutor(ThreadFactory)}, as {@link #newFixedThreadPool(int)}.
     *
     * @param factory the factory each task's thread comes from
     * @return the new executor
     * @since 1.13.2
     */
    public static ExecutorService newThreadPerTaskExecutor(ThreadFactory factory) {
        ControlledSchedule.point();
        return created(Executors.newThreadPerTaskExecutor(factory));
    }

    /**
     * Wrappers a woven {@code Executors.unconfigurable*} call made, to the executor each forwards
     * to (#1107). Weak on the wrapper, which the executor behind it never references.
     */
    private static final Map<Executor, Executor> UNCONFIGURABLE =
            Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * Weaves {@code Executors.unconfigurableExecutorService(ExecutorService)}: remembers what the
     * wrapper forwards to, so a woven {@code execute} on it decides by the executor behind it
     * (#1107). kotlinx's {@code newSingleThreadContext} wraps a {@code ScheduledThreadPoolExecutor}
     * this way, and without the look-through nothing its thread did reached a detector.
     *
     * @param executor the executor to wrap
     * @return what the JDK returns
     * @since 1.14.1
     */
    public static ExecutorService unconfigurableExecutorService(ExecutorService executor) {
        ControlledSchedule.point();
        ExecutorService wrapper = Executors.unconfigurableExecutorService(executor);
        UNCONFIGURABLE.put(wrapper, executor);
        return wrapper;
    }

    /**
     * Weaves {@code Executors.unconfigurableScheduledExecutorService(ScheduledExecutorService)}, as
     * {@link #unconfigurableExecutorService}.
     *
     * @param executor the executor to wrap
     * @return what the JDK returns
     * @since 1.14.1
     */
    public static ScheduledExecutorService unconfigurableScheduledExecutorService(
            ScheduledExecutorService executor) {
        ControlledSchedule.point();
        ScheduledExecutorService wrapper = Executors.unconfigurableScheduledExecutorService(executor);
        UNCONFIGURABLE.put(wrapper, executor);
        return wrapper;
    }

    /**
     * Weaves {@code Exchanger.exchange(Object)}: this thread's accesses are published through the
     * object it hands over, and it receives what its partner published through the one it got
     * back (#741). An exchange that threw handed nothing over, and its release is withdrawn.
     *
     * @param receiver the exchanger
     * @param item     the object handed over
     * @return the partner's object
     * @throws InterruptedException if interrupted while waiting
     * @since 1.12.3
     */
    public static @Nullable Object exchange(Exchanger<Object> receiver, @Nullable Object item)
            throws InterruptedException {
        ControlledSchedule.point();
        HappensBefore.release(item);
        Object received;
        boolean exchanged = false;
        try {
            received = receiver.exchange(item);
            exchanged = true;
        } finally {
            if (!exchanged) {
                HappensBefore.retract(item);
            }
        }
        HappensBefore.acquire(received);
        return received;
    }

    /**
     * Weaves {@code Exchanger.exchange(Object, long, TimeUnit)}, as
     * {@link #exchange(Exchanger, Object)}; one that timed out handed nothing over.
     *
     * @param receiver the exchanger
     * @param item     the object handed over
     * @param timeout  how long to wait for a partner
     * @param unit     the unit of {@code timeout}
     * @return the partner's object
     * @throws InterruptedException if interrupted while waiting
     * @throws TimeoutException     if no partner arrived in time
     * @since 1.12.3
     */
    public static @Nullable Object exchange(Exchanger<Object> receiver, @Nullable Object item,
                                            long timeout, TimeUnit unit)
            throws InterruptedException, TimeoutException {
        ControlledSchedule.point();
        HappensBefore.release(item);
        Object received;
        boolean exchanged = false;
        try {
            received = receiver.exchange(item, timeout, unit);
            exchanged = true;
        } finally {
            if (!exchanged) {
                HappensBefore.retract(item);
            }
        }
        HappensBefore.acquire(received);
        return received;
    }

    /**
     * Weaves {@code Executor.execute(Runnable)} (#741, #834): on an executor that never hands the
     * task back, the task runs as a {@link HandedTask}, so it starts ordered after this call, and
     * the thread running it is attributed to the run while it does. There is no future, so nothing
     * is ordered after the task.
     *
     * <p>Only the JDK's own {@code ForkJoinPool}, {@code ScheduledThreadPoolExecutor} and the
     * thread-per-task executor behind {@code Executors.newVirtualThreadPerTaskExecutor()} qualify,
     * by exact class: the first runs it inside its own adapter and returns no queued task from
     * {@code shutdownNow}, the second queues its own futures, and the third queues nothing. A
     * {@code ThreadPoolExecutor} qualifies too, inside a run (#1155), and so does a subclass that
     * overrides none of the methods a task reaches (#1173), and a wrapper {@code Executors} built
     * around any of these (#1107, #1269); see {@link #executesInvisibly}. Any
     * other subclass's tasks are left alone, since its {@code beforeExecute} would see the wrapper,
     * as are those of any executor outside the JDK's.
     *
     * @param receiver the executor the call site invoked
     * @param command  what to run; the executor rejects {@code null}
     * @since 1.12.4
     */
    public static void execute(Executor receiver, Runnable command) {
        // Ahead of the call, unlike the records above: an executor that runs the task inline
        // drains before execute returns, and the drain's own add would replace the add this
        // schedule answers (#1950). A refusal withdraws the gate it opened, below.
        Object gated = drainScheduled(receiver, command);
        ControlledSchedule.point();
        // The NullPointerException the call itself throws for a missing task.
        Objects.requireNonNull(command);
        taskSubmitted(receiver);
        HandedTask handed = null;
        try {
            if (!(command instanceof ForkJoinTask) && executesInvisibly(receiver)) {
                handed = new HandedTask(command).endsIn(receiver).drains(gated != null ? gated : carried(command));
                ThreadPoolExecutor pool = threadPool(receiver); // behind an Executors wrapper too (#2242 review)
                if (pool != null && refusesToItsOwnHandler(pool)) {
                    executeWhereAHandlerMayQueue(pool, command, handed);
                } else {
                    receiver.execute(handed);
                }
                handed.wasHandedOver();
                taskTaken(receiver);
                return;
            }
            if (receiver instanceof ThreadPoolExecutor pool && wrapsAtItsSuperCall(pool)) {
                executeThroughOverride(pool, command, gated != null ? gated : carried(command));
                taskTaken(receiver);
                return;
            }
            MissedSignalDetector.agentPassUnseen(gated != null ? gated : carried(command));
            receiver.execute(command);
            taskTaken(receiver);
        } catch (RejectedExecutionException e) {
            if (handed != null) {
                handed.abandoned();
            }
            scheduleRefused(gated);
            throw rejected(receiver, e);
        } catch (RuntimeException | Error e) {
            // Any other throw means the task never ran (#1360), or ran inline under a caller-runs
            // policy and threw, which already marked its slot done; marking it again is a no-op.
            if (handed != null) {
                handed.abandoned();
            }
            scheduleRefused(gated);
            throw e;
        }
    }

    /**
     * One parallel {@code forEach} the run started (#1156): the common pool's workers help it in
     * JDK code the agent does not weave, so nothing attributes them to the run on its own.
     *
     * <p>An element on a helping thread runs as a small handed task: ordered after the call, with
     * the run lent to the thread and the task token published around it. The caller's own elements
     * need none of that. When the operation returns, the caller receives each helper's clock, since
     * a terminal operation has joined its tasks: reading a result afterwards is correct. No element
     * is ordered against another, which is the race this exists to see.
     */
    static final class ParallelForEach extends Handed {

        private final Thread caller = Thread.currentThread();
        private final HappensBefore.Stamp started = HappensBefore.handOff();
        private final long token = TOKENS.incrementAndGet();
        private final @Nullable AsyncTestContext startedIn = AsyncTestContext.agentContext();
        /** The run's lock-order validator, and the locks the caller holds while it waits for the helpers (#2279). */
        private final @Nullable LockOrderValidator order = startedIn == null ? null : startedIn.lockOrderValidator;
        private final @Nullable CarriedLocks startedUnder = order == null ? null : order.handingOver();
        /**
         * How the threads that ran elements stood when they last did, per phase of the pipeline: a
         * {@code sorted} takes in every element before it hands on the first, so what runs after one comes
         * after all that ran before it.
         */
        private final List<Map<Long, HappensBefore.Stamp>> helpers;

        ParallelForEach() {
            this(null);
        }

        /** Lends itself to every slot of {@code stages}, the woven stages behind the operation. */
        ParallelForEach(@Nullable List<StageSlot> stages) {
            TelemetryRegistry.taskSubmitted(token);
            int phases = 1;
            for (StageSlot slot : stages == null ? List.<StageSlot>of() : stages) {
                slot.phase = phases - 1;
                if (slot.sorts) {
                    phases++;
                }
            }
            List<Map<Long, HappensBefore.Stamp>> each = new ArrayList<>(phases);
            for (int i = 0; i < phases; i++) {
                each.add(new ConcurrentHashMap<>());
            }
            helpers = each;
        }

        /** Runs {@code body}, a lambda of the terminal operation. */
        void element(Runnable body) {
            element(helpers.size() - 1, body);
        }

        /** Runs {@code body}, a lambda of a stage in {@code phase}. */
        @SuppressWarnings("ReferenceEquality") // the calling thread, by identity
        void element(int phase, Runnable body) {
            receiveUpTo(phase - 1);
            Map<Long, HappensBefore.Stamp> ran = helpers.get(phase);
            Thread thread = Thread.currentThread();
            if (thread == caller) { // NOPMD CompareObjectsWithEquals - the same thread
                body.run();
                // For a combine on a helper, which may merge what this element built (#1172).
                ran.put(thread.threadId(), HappensBefore.handOff());
                return;
            }
            HappensBefore.receive(started);
            AsyncTestContext lentBefore = AsyncTestContext.lend(startedIn);
            Object orderBefore = LockOrderValidator.taskStarting(order, startedUnder);
            TelemetryRegistry.taskStarted(token);
            long taskBefore = enterTask();
            try {
                body.run();
            } finally {
                ran.put(thread.threadId(), HappensBefore.handOff());
                TelemetryRegistry.taskEnded();
                leaveTask(taskBefore);
                LockOrderValidator.taskEnded(orderBefore);
                AsyncTestContext.restoreLent(lentBefore);
            }
        }

        /**
         * Runs {@code body}, a combiner, a reduce operator or a comparator, as an element ordered
         * after every element that finished before it (#1172).
         *
         * <p>Each of these merges what other subtasks built, and the operation runs it only once
         * those subtasks are done; the fork and join that order them are JDK code the agent does
         * not see. Every element publishes its thread's clock when it ends, so receiving all of
         * them covers the subtasks being merged. It may also cover a subtask that finished but is
         * not merged here, which the read of the map that carries the clocks does order.
         */
        void combined(Runnable body) {
            combined(helpers.size() - 1, body);
        }

        /** {@link #combined(Runnable)} for a comparator of a {@code sorted} stage in {@code phase}. */
        void combined(int phase, Runnable body) {
            receiveUpTo(phase);
            element(phase, body);
        }

        private void receiveUpTo(int phase) {
            for (int i = 0; i <= phase; i++) {
                helpers.get(i).values().forEach(HappensBefore::receive);
            }
        }

        /** The clock of the thread that ran the latest {@link #ordered} action, taken as it ended. */
        private volatile HappensBefore.@Nullable Stamp lastOrdered;

        /**
         * Runs {@code body}, a {@code forEachOrdered} action, as an element ordered after the
         * action before it.
         *
         * <p>{@code forEachOrdered} promises that the action for one element happens-before the
         * action for the next, whichever threads run them; the hand-over between those threads
         * is JDK code the agent does not see. Each action receives the clock its predecessor
         * published, so state only the actions touch, an {@code ArrayList} they fill, is not
         * read as raced. Nothing else is ordered: a {@code map} lambda upstream still runs
         * unordered against its siblings and against the actions.
         */
        void ordered(Runnable body) {
            HappensBefore.Stamp before = lastOrdered;
            if (before != null) {
                HappensBefore.receive(before);
            }
            try {
                element(body);
            } finally {
                lastOrdered = HappensBefore.handOff();
            }
        }

        /** Orders the caller after every helper; the operation has returned. */
        void joined() {
            receiveUpTo(helpers.size() - 1);
        }
    }

    /**
     * Weaves {@code Stream.forEach}: see {@link ParallelForEach}. A sequential stream, or one outside
     * a run, takes the call as it was (#1156).
     *
     * @param receiver the stream
     * @param action   what to run for each element
     * @since 1.14.1
     */
    public static void streamForEach(Stream<Object> receiver, Consumer<Object> action) {
        Objects.requireNonNull(action);
        parallelTerminal(receiver, operation -> {
            receiver.forEach(operation == null ? action
                    : value -> operation.element(() -> action.accept(value)));
            return null;
        });
    }

    // --- The rest of a parallel Stream pipeline (#1172) ----------------------------------------

    /**
     * A lambda the run gave to {@code map}, {@code filter} or {@code peek}, waiting for the
     * terminal operation that runs it (#1172).
     *
     * <p>An intermediate operation only builds: whether the stream runs in parallel, and when the
     * caller's writes are ordered before its elements, is settled by the terminal operation. So
     * the woven terminal operation lends its {@link ParallelForEach} to every slot of its pipeline
     * for as long as it runs. A slot nothing lends to runs its lambda as it was: a pipeline whose
     * terminal operation is not woven, such as {@code iterator()}, would have no join to order the
     * caller after its helpers, and lending them the run without one would report the read of a
     * result as a race.
     */
    static final class StageSlot {

        /** Whether every element has passed this stage before one leaves it: a {@code sorted}. */
        private final boolean sorts;

        /** How many such stages come before this one; written before {@link #operation}, and read after it. */
        private int phase;

        private volatile @Nullable ParallelForEach operation;

        StageSlot() {
            this(false);
        }

        StageSlot(boolean sorts) {
            this.sorts = sorts;
        }

        <T> T element(Supplier<T> body) {
            ParallelForEach running = operation;
            return running == null ? body.get() : resultOf(wrapped -> running.element(phase, wrapped), body);
        }

        /** Runs a {@code sorted} comparator, which compares what other subtasks produced, as a combine. */
        <T> T combine(Supplier<T> body) {
            ParallelForEach running = operation;
            return running == null ? body.get() : resultOf(wrapped -> running.combined(phase, wrapped), body);
        }
    }

    /** {@return what {@code body} returned when {@code runner} ran it} */
    @SuppressWarnings("unchecked")
    private static <T> T resultOf(Consumer<Runnable> runner, Supplier<T> body) {
        Object[] result = new Object[1];
        runner.accept(() -> result[0] = body.get());
        return (T) result[0];
    }

    /**
     * Per stream a woven intermediate operation returned: the slots of every woven stage behind it.
     * Weak in the stream, which an abandoned pipeline drops, and holding only the slots, which hold
     * nothing of the stream.
     */
    private static final Map<BaseStream<?, ?>, List<StageSlot>> PIPELINES =
            Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * Runs {@code body} as an element of {@code operation}, or as it was when there is none.
     *
     * @param operation the parallel operation running it, or null
     * @param body      the lambda's own work
     * @param <T>       what it returns
     * @return what {@code body} returned
     */
    private static <T> T inElement(@Nullable ParallelForEach operation, Supplier<T> body) {
        return operation == null ? body.get() : resultOf(operation::element, body);
    }

    /**
     * Runs {@code body} as a combine of {@code operation} ({@link ParallelForEach#combined}), or as
     * it was when there is none.
     *
     * @param operation the parallel operation running it, or null
     * @param body      the combine's own work
     * @param <T>       what it returns
     * @return what {@code body} returned
     */
    private static <T> T inCombine(@Nullable ParallelForEach operation, Supplier<T> body) {
        return operation == null ? body.get() : resultOf(operation::combined, body);
    }

    /**
     * Records that {@code result} is {@code receiver} with one more woven stage, {@code slot}, or
     * with none for a stage that runs no lambda, such as {@code boxed}. {@code receiver} is linked
     * now and can no longer be operated on, so its entry goes. The two may be different kinds of
     * stream: {@code mapToInt} turns a {@code Stream} into an {@code IntStream}, and the slots go
     * along with it.
     */
    private static <S extends BaseStream<?, ?>> S staged(BaseStream<?, ?> receiver, S result,
                                                         @Nullable StageSlot slot) {
        List<StageSlot> behind = PIPELINES.remove(receiver);
        List<StageSlot> slots = new ArrayList<>(behind == null ? List.of() : behind);
        if (slot != null) {
            slots.add(slot);
        }
        if (!slots.isEmpty()) {
            PIPELINES.put(result, slots);
        }
        return result;
    }

    /** {@link #staged} for a {@code sorted} that runs no lambda: it only parts what ran before it from what runs after. */
    private static <S extends BaseStream<?, ?>> S sortedStage(BaseStream<?, ?> receiver, S result) {
        return AsyncTestContext.agentContext() == null ? result
                : staged(receiver, result, PIPELINES.containsKey(receiver) ? new StageSlot(true) : null);
    }

    /**
     * Runs one terminal operation on {@code receiver}: with a fresh {@link ParallelForEach} lent to
     * every woven stage of its pipeline when the stream is parallel and a run is in progress, and
     * with null and no slot touched otherwise, which is the call as it was.
     *
     * <p>Every terminal operation of a stream waits for the tasks it forked, short-circuiting ones
     * included, so when it returns no helper is still running a lambda of it: the slots are
     * cleared and the caller receives every helper's clock, as after {@code forEach} (#1156).
     *
     * @param receiver  the stream
     * @param operation the terminal operation, given the parallel operation or null
     * @param <T>       what it returns
     * @return what it returned
     */
    private static <T> T parallelTerminal(BaseStream<?, ?> receiver,
                                          Function<@Nullable ParallelForEach, T> operation) {
        ControlledSchedule.point();
        List<StageSlot> stages = PIPELINES.remove(receiver);
        if (!receiver.isParallel() || AsyncTestContext.agentContext() == null) {
            return operation.apply(null);
        }
        ParallelForEach parallel = new ParallelForEach(stages);
        if (stages != null) {
            stages.forEach(slot -> slot.operation = parallel);
        }
        try {
            return operation.apply(parallel);
        } finally {
            if (stages != null) {
                stages.forEach(slot -> slot.operation = null);
            }
            parallel.joined();
        }
    }

    // --- Parallel bulk operations outside the Stream API --------------------------------------

    /**
     * Runs one parallel bulk operation that is not a stream, a {@code ConcurrentHashMap.forEach}
     * with a parallelism threshold or an {@code Arrays.parallelSetAll}: with a fresh
     * {@link ParallelForEach} when a run is in progress, and with null otherwise, which is the call
     * as it was. Each returns only once every task it forked is done, so the caller then receives
     * every helper's clock, as after a stream's {@code forEach} (#1156).
     */
    private static void parallelBulk(Consumer<@Nullable ParallelForEach> operation) {
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            operation.accept(null);
            return;
        }
        ParallelForEach parallel = new ParallelForEach();
        try {
            operation.accept(parallel);
        } finally {
            parallel.joined();
        }
    }

    /**
     * Weaves {@code ConcurrentHashMap.forEach(long, BiConsumer)}: the common pool's workers run the
     * action once the map holds at least {@code parallelismThreshold} mappings, so each runs as an
     * element of a {@link ParallelForEach}. Outside a run the call is as it was.
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the work across the pool
     * @param action               what to run for each mapping
     * @since 1.14.3
     */
    public static void concurrentMapForEach(ConcurrentHashMap<Object, Object> receiver, // NOPMD LooseCoupling - the threshold forms are declared by ConcurrentHashMap
                                            long parallelismThreshold,
                                            BiConsumer<Object, Object> action) {
        Objects.requireNonNull(action);
        BiConsumer<Object, Object> receiving = (key, value) -> {
            receiveFrom(receiver, key);
            receiveFrom(receiver, value);
            action.accept(key, value);
        };
        parallelBulk(operation -> receiver.forEach(parallelismThreshold, operation == null ? receiving
                : (key, value) -> operation.element(() -> receiving.accept(key, value))));
    }

    /**
     * Weaves {@code ConcurrentHashMap.forEachKey(long, Consumer)}, as {@link #concurrentMapForEach}.
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the work across the pool
     * @param action               what to run for each key
     * @since 1.14.3
     */
    public static void concurrentMapForEachKey(ConcurrentHashMap<Object, Object> receiver, // NOPMD LooseCoupling - the threshold forms are declared by ConcurrentHashMap
                                               long parallelismThreshold, Consumer<Object> action) {
        Objects.requireNonNull(action);
        Consumer<Object> receiving = receivingFrom(receiver, action);
        parallelBulk(operation -> receiver.forEachKey(parallelismThreshold, operation == null ? receiving
                : key -> operation.element(() -> receiving.accept(key))));
    }

    /**
     * Weaves {@code ConcurrentHashMap.forEachValue(long, Consumer)}, as
     * {@link #concurrentMapForEach}.
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the work across the pool
     * @param action               what to run for each value
     * @since 1.14.3
     */
    public static void concurrentMapForEachValue(ConcurrentHashMap<Object, Object> receiver, // NOPMD LooseCoupling - the threshold forms are declared by ConcurrentHashMap
                                                 long parallelismThreshold, Consumer<Object> action) {
        Objects.requireNonNull(action);
        Consumer<Object> receiving = receivingFrom(receiver, action);
        parallelBulk(operation -> receiver.forEachValue(parallelismThreshold, operation == null ? receiving
                : value -> operation.element(() -> receiving.accept(value))));
    }

    /**
     * Weaves {@code ConcurrentHashMap.forEachEntry(long, Consumer)}, as
     * {@link #concurrentMapForEach}.
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the work across the pool
     * @param action               what to run for each entry
     * @since 1.14.3
     */
    public static void concurrentMapForEachEntry(ConcurrentHashMap<Object, Object> receiver, // NOPMD LooseCoupling - the threshold forms are declared by ConcurrentHashMap
                                                 long parallelismThreshold,
                                                 Consumer<Map.Entry<Object, Object>> action) {
        Objects.requireNonNull(action);
        Consumer<Map.Entry<Object, Object>> receiving = entry -> {
            receiveFrom(receiver, entry.getKey());
            receiveFrom(receiver, entry.getValue());
            action.accept(entry);
        };
        parallelBulk(operation -> receiver.forEachEntry(parallelismThreshold, operation == null ? receiving
                : entry -> operation.element(() -> receiving.accept(entry))));
    }

    /**
     * Receives what a threshold {@code forEach} hands its action or transformer from {@code map}, as
     * a {@code get} receives the value it returns: the map orders the put before it (#1375).
     */
    private static void receiveFrom(Map<?, ?> map, @Nullable Object element) {
        if (element != null && HappensBefore.publishesElements(map)) {
            HappensBefore.acquire(element);
        }
    }

    /** {@return {@code action}, receiving each key or value from {@code map} before it runs (#1375)} */
    private static Consumer<Object> receivingFrom(Map<?, ?> map, Consumer<Object> action) {
        return element -> {
            receiveFrom(map, element);
            action.accept(element);
        };
    }

    /**
     * Runs {@code transformer} as an element of {@code operation}, or as it was when it is null.
     * The transformer and the action of one mapping run one after the other on the same thread,
     * so each is an element of its own.
     */
    private static <A, B> Function<A, B> transformerElement(@Nullable ParallelForEach operation,
                                                            Function<A, B> transformer) {
        if (operation == null) {
            return transformer;
        }
        return input -> {
            List<B> result = new ArrayList<>(1);
            operation.element(() -> result.add(transformer.apply(input)));
            return result.get(0);
        };
    }

    /** {@return {@code action} run as an element of {@code operation}, or as it was when it is null} */
    private static <A> Consumer<A> actionElement(@Nullable ParallelForEach operation, Consumer<A> action) {
        return operation == null ? action : value -> operation.element(() -> action.accept(value));
    }

    /**
     * Weaves {@code ConcurrentHashMap.forEach(long, BiFunction, Consumer)}, as
     * {@link #concurrentMapForEach}: the transformer and the action each run as an element.
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the work across the pool
     * @param transformer          what turns each mapping into the action's input, or null to skip it
     * @param action               what to run for each non-null transformation
     * @since 1.14.3
     */
    public static void concurrentMapForEach(ConcurrentHashMap<Object, Object> receiver, // NOPMD LooseCoupling - the threshold forms are declared by ConcurrentHashMap
                                            long parallelismThreshold,
                                            BiFunction<Object, Object, Object> transformer,
                                            Consumer<Object> action) {
        Objects.requireNonNull(transformer);
        Objects.requireNonNull(action);
        BiFunction<Object, Object, Object> receiving = (key, value) -> {
            receiveFrom(receiver, key);
            receiveFrom(receiver, value);
            return transformer.apply(key, value);
        };
        parallelBulk(operation -> receiver.forEach(parallelismThreshold, operation == null ? receiving
                        : (key, value) -> {
                            List<Object> result = new ArrayList<>(1);
                            operation.element(() -> result.add(receiving.apply(key, value)));
                            return result.get(0);
                        },
                actionElement(operation, action)));
    }

    /**
     * Weaves {@code ConcurrentHashMap.forEachKey(long, Function, Consumer)}, as
     * {@link #concurrentMapForEach}.
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the work across the pool
     * @param transformer          what turns each key into the action's input, or null to skip it
     * @param action               what to run for each non-null transformation
     * @since 1.14.3
     */
    public static void concurrentMapForEachKey(ConcurrentHashMap<Object, Object> receiver, // NOPMD LooseCoupling - the threshold forms are declared by ConcurrentHashMap
                                               long parallelismThreshold,
                                               Function<Object, Object> transformer,
                                               Consumer<Object> action) {
        Objects.requireNonNull(transformer);
        Objects.requireNonNull(action);
        Function<Object, Object> receiving = input -> {
            receiveFrom(receiver, input);
            return transformer.apply(input);
        };
        parallelBulk(operation -> receiver.forEachKey(parallelismThreshold,
                transformerElement(operation, receiving), actionElement(operation, action)));
    }

    /**
     * Weaves {@code ConcurrentHashMap.forEachValue(long, Function, Consumer)}, as
     * {@link #concurrentMapForEach}.
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the work across the pool
     * @param transformer          what turns each value into the action's input, or null to skip it
     * @param action               what to run for each non-null transformation
     * @since 1.14.3
     */
    public static void concurrentMapForEachValue(ConcurrentHashMap<Object, Object> receiver, // NOPMD LooseCoupling - the threshold forms are declared by ConcurrentHashMap
                                                 long parallelismThreshold,
                                                 Function<Object, Object> transformer,
                                                 Consumer<Object> action) {
        Objects.requireNonNull(transformer);
        Objects.requireNonNull(action);
        Function<Object, Object> receiving = input -> {
            receiveFrom(receiver, input);
            return transformer.apply(input);
        };
        parallelBulk(operation -> receiver.forEachValue(parallelismThreshold,
                transformerElement(operation, receiving), actionElement(operation, action)));
    }

    /**
     * Weaves {@code ConcurrentHashMap.forEachEntry(long, Function, Consumer)}, as
     * {@link #concurrentMapForEach}.
     *
     * @param receiver             the map
     * @param parallelismThreshold the size from which the map splits the work across the pool
     * @param transformer          what turns each entry into the action's input, or null to skip it
     * @param action               what to run for each non-null transformation
     * @since 1.14.3
     */
    public static void concurrentMapForEachEntry(ConcurrentHashMap<Object, Object> receiver, // NOPMD LooseCoupling - the threshold forms are declared by ConcurrentHashMap
                                                 long parallelismThreshold,
                                                 Function<Map.Entry<Object, Object>, Object> transformer,
                                                 Consumer<Object> action) {
        Objects.requireNonNull(transformer);
        Objects.requireNonNull(action);
        Function<Map.Entry<Object, Object>, Object> receiving = entry -> {
            receiveFrom(receiver, entry.getKey());
            receiveFrom(receiver, entry.getValue());
            return transformer.apply(entry);
        };
        parallelBulk(operation -> receiver.forEachEntry(parallelismThreshold,
                transformerElement(operation, receiving), actionElement(operation, action)));
    }

    /**
     * Weaves {@code Arrays.parallelSetAll(Object[], IntFunction)}: the common pool's workers call
     * the generator, so each call runs as an element of a {@link ParallelForEach}. Outside a run
     * the call is as it was.
     *
     * @param array     the array to fill
     * @param generator what computes the value at each index
     * @since 1.14.3
     */
    public static void arraysParallelSetAll(Object[] array, IntFunction<Object> generator) {
        Objects.requireNonNull(generator);
        parallelBulk(operation -> Arrays.parallelSetAll(array, operation == null ? generator : index -> {
            Object[] value = new Object[1];
            operation.element(() -> value[0] = generator.apply(index));
            return value[0];
        }));
    }

    /**
     * Weaves {@code Arrays.parallelSetAll(int[], IntUnaryOperator)}, as the {@code Object[]} form.
     *
     * @param array     the array to fill
     * @param generator what computes the value at each index
     * @since 1.14.3
     */
    public static void arraysParallelSetAll(int[] array, IntUnaryOperator generator) {
        Objects.requireNonNull(generator);
        parallelBulk(operation -> Arrays.parallelSetAll(array, operation == null ? generator : index -> {
            int[] value = new int[1];
            operation.element(() -> value[0] = generator.applyAsInt(index));
            return value[0];
        }));
    }

    /**
     * Weaves {@code Arrays.parallelSetAll(long[], IntToLongFunction)}, as the {@code Object[]} form.
     *
     * @param array     the array to fill
     * @param generator what computes the value at each index
     * @since 1.14.3
     */
    public static void arraysParallelSetAll(long[] array, IntToLongFunction generator) {
        Objects.requireNonNull(generator);
        parallelBulk(operation -> Arrays.parallelSetAll(array, operation == null ? generator : index -> {
            long[] value = new long[1];
            operation.element(() -> value[0] = generator.applyAsLong(index));
            return value[0];
        }));
    }

    /**
     * Weaves {@code Arrays.parallelSetAll(double[], IntToDoubleFunction)}, as the {@code Object[]}
     * form.
     *
     * @param array     the array to fill
     * @param generator what computes the value at each index
     * @since 1.14.3
     */
    public static void arraysParallelSetAll(double[] array, IntToDoubleFunction generator) {
        Objects.requireNonNull(generator);
        parallelBulk(operation -> Arrays.parallelSetAll(array, operation == null ? generator : index -> {
            double[] value = new double[1];
            operation.element(() -> value[0] = generator.applyAsDouble(index));
            return value[0];
        }));
    }

    /**
     * Weaves {@code Stream.map}: see {@link StageSlot}. Outside a run the call is as it was.
     *
     * @param receiver the stream
     * @param mapper   the function given to each element
     * @return the mapped stream
     * @since 1.14.2
     */
    public static Stream<Object> streamMap(Stream<Object> receiver, Function<Object, Object> mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.map(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.map(value -> slot.element(() -> mapper.apply(value))), slot);
    }

    /**
     * Weaves {@code Stream.filter}, as {@link #streamMap}.
     *
     * @param receiver  the stream
     * @param predicate what keeps an element
     * @return the filtered stream
     * @since 1.14.2
     */
    public static Stream<Object> streamFilter(Stream<Object> receiver, Predicate<Object> predicate) {
        Objects.requireNonNull(predicate);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.filter(predicate);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver,
                receiver.filter(value -> slot.element(() -> predicate.test(value))), slot);
    }

    /**
     * Weaves {@code Stream.peek}, as {@link #streamMap}.
     *
     * @param receiver the stream
     * @param action   what to run for each element as it passes
     * @return the peeked stream
     * @since 1.14.2
     */
    public static Stream<Object> streamPeek(Stream<Object> receiver, Consumer<Object> action) {
        Objects.requireNonNull(action);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.peek(action);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.peek(value -> slot.element(() -> {
            action.accept(value);
            return null;
        })), slot);
    }

    /**
     * Weaves {@code Stream.forEachOrdered}, as {@link #streamForEach}, with each action ordered
     * after the one before it ({@link ParallelForEach#ordered}).
     *
     * @param receiver the stream
     * @param action   what to run for each element, in encounter order
     * @since 1.14.2
     */
    public static void streamForEachOrdered(Stream<Object> receiver, Consumer<Object> action) {
        Objects.requireNonNull(action);
        parallelTerminal(receiver, operation -> {
            receiver.forEachOrdered(operation == null ? action
                    : value -> operation.ordered(() -> action.accept(value)));
            return null;
        });
    }

    /**
     * Weaves {@code Stream.collect(Collector)}: the pipeline's woven stages run as its elements.
     * The collector's own functions are left as they are; the JDK's run no woven code.
     *
     * @param receiver  the stream
     * @param collector what accumulates the elements, run as it is
     * @return what the collector produced
     * @since 1.14.2
     */
    public static Object streamCollect(Stream<Object> receiver, Collector<? super Object, ?, ?> collector) {
        Objects.requireNonNull(collector);
        return parallelTerminal(receiver, operation -> operation == null
                ? receiver.collect(collector) : receiver.collect(lent(operation, collector)));
    }

    /**
     * {@return {@code collector} with its supplier and accumulator run as elements of
     * {@code operation}, and its combiner as a combine (#1172)} The finisher runs on the caller
     * once the operation has joined, and the characteristics are the collector's own, so an
     * identity finish still hands back the container.
     */
    @SuppressWarnings("unchecked")
    private static Collector<Object, Object, Object> lent(ParallelForEach operation,
                                                         Collector<? super Object, ?, ?> given) {
        Collector<Object, Object, Object> collector = (Collector<Object, Object, Object>) given;
        Supplier<Object> supplier = collector.supplier();
        BiConsumer<Object, Object> accumulator = collector.accumulator();
        BinaryOperator<Object> combiner = collector.combiner();
        return new Collector<>() {
            @Override
            public Supplier<Object> supplier() {
                return () -> inElement(operation, supplier);
            }

            @Override
            public BiConsumer<Object, Object> accumulator() {
                return (container, value) -> inElement(operation, () -> {
                    accumulator.accept(container, value);
                    return null;
                });
            }

            @Override
            public BinaryOperator<Object> combiner() {
                return (left, right) -> inCombine(operation, () -> combiner.apply(left, right));
            }

            @Override
            public Function<Object, Object> finisher() {
                return collector.finisher();
            }

            @Override
            public Set<Collector.Characteristics> characteristics() {
                return collector.characteristics();
            }
        };
    }

    /**
     * Weaves {@code Stream.collect(Supplier, BiConsumer, BiConsumer)}: supplier and accumulator run
     * as elements, and the combiner, which merges containers other subtasks filled, as a combine.
     *
     * @param receiver    the stream
     * @param supplier    makes a container
     * @param accumulator adds an element to one
     * @param combiner    merges two
     * @return the container
     * @since 1.14.2
     */
    public static Object streamCollect(Stream<Object> receiver, Supplier<Object> supplier,
                                       BiConsumer<Object, Object> accumulator,
                                       BiConsumer<Object, Object> combiner) {
        Objects.requireNonNull(supplier);
        Objects.requireNonNull(accumulator);
        Objects.requireNonNull(combiner);
        return parallelTerminal(receiver, operation -> operation == null
                ? receiver.collect(supplier, accumulator, combiner)
                : receiver.collect(() -> inElement(operation, supplier),
                        (container, value) -> inElement(operation, () -> {
                            accumulator.accept(container, value);
                            return null;
                        }),
                        (left, right) -> inCombine(operation, () -> {
                            combiner.accept(left, right);
                            return null;
                        })));
    }

    /**
     * Weaves {@code Stream.reduce(BinaryOperator)}: the accumulator runs as a combine, since it
     * also merges partial results other subtasks built ({@link ParallelForEach#combined}).
     *
     * @param receiver    the stream
     * @param accumulator combines two values
     * @return the reduction, if any element
     * @since 1.14.2
     */
    public static Optional<Object> streamReduce(Stream<Object> receiver, BinaryOperator<Object> accumulator) {
        Objects.requireNonNull(accumulator);
        return parallelTerminal(receiver, operation -> receiver.reduce(operation == null ? accumulator
                : (left, right) -> inCombine(operation, () -> accumulator.apply(left, right))));
    }

    /**
     * Weaves {@code Stream.reduce(Object, BinaryOperator)}, as {@link #streamReduce(Stream, BinaryOperator)}.
     *
     * @param receiver    the stream
     * @param identity    the identity value
     * @param accumulator combines two values
     * @return the reduction
     * @since 1.14.2
     */
    public static Object streamReduce(Stream<Object> receiver, Object identity,
                                      BinaryOperator<Object> accumulator) {
        Objects.requireNonNull(accumulator);
        return parallelTerminal(receiver, operation -> receiver.reduce(identity, operation == null
                ? accumulator
                : (left, right) -> inCombine(operation, () -> accumulator.apply(left, right))));
    }

    /**
     * Weaves {@code Stream.reduce(Object, BiFunction, BinaryOperator)}: the accumulator runs as an
     * element and the combiner as a combine.
     *
     * @param receiver    the stream
     * @param identity    the identity value
     * @param accumulator folds an element into a partial result
     * @param combiner    merges two partial results
     * @return the reduction
     * @since 1.14.2
     */
    public static Object streamReduce(Stream<Object> receiver, Object identity,
                                      BiFunction<Object, Object, Object> accumulator,
                                      BinaryOperator<Object> combiner) {
        Objects.requireNonNull(accumulator);
        Objects.requireNonNull(combiner);
        return parallelTerminal(receiver, operation -> operation == null
                ? receiver.reduce(identity, accumulator, combiner)
                : receiver.reduce(identity,
                        (partial, value) -> inElement(operation, () -> accumulator.apply(partial, value)),
                        (left, right) -> inCombine(operation, () -> combiner.apply(left, right))));
    }

    /**
     * Weaves {@code Stream.min(Comparator)}: the comparator runs as a combine, since it compares
     * elements other subtasks produced.
     *
     * @param receiver   the stream
     * @param comparator orders two values
     * @return the least, if any element
     * @since 1.14.2
     */
    public static Optional<Object> streamMin(Stream<Object> receiver, Comparator<Object> comparator) {
        Objects.requireNonNull(comparator);
        return parallelTerminal(receiver, operation -> receiver.min(compared(operation, comparator)));
    }

    /**
     * Weaves {@code Stream.max(Comparator)}, as {@link #streamMin}.
     *
     * @param receiver   the stream
     * @param comparator orders two values
     * @return the greatest, if any element
     * @since 1.14.2
     */
    public static Optional<Object> streamMax(Stream<Object> receiver, Comparator<Object> comparator) {
        Objects.requireNonNull(comparator);
        return parallelTerminal(receiver, operation -> receiver.max(compared(operation, comparator)));
    }

    private static Comparator<Object> compared(@Nullable ParallelForEach operation,
                                               Comparator<Object> comparator) {
        return operation == null ? comparator
                : (left, right) -> inCombine(operation, () -> comparator.compare(left, right));
    }

    /**
     * Weaves {@code Stream.anyMatch}: the predicate runs as an element.
     *
     * @param receiver  the stream
     * @param predicate the test
     * @return whether any element passed
     * @since 1.14.2
     */
    public static boolean streamAnyMatch(Stream<Object> receiver, Predicate<Object> predicate) {
        Objects.requireNonNull(predicate);
        return parallelTerminal(receiver, operation -> receiver.anyMatch(tested(operation, predicate)));
    }

    /**
     * Weaves {@code Stream.allMatch}, as {@link #streamAnyMatch}.
     *
     * @param receiver  the stream
     * @param predicate the test
     * @return whether every element passed
     * @since 1.14.2
     */
    public static boolean streamAllMatch(Stream<Object> receiver, Predicate<Object> predicate) {
        Objects.requireNonNull(predicate);
        return parallelTerminal(receiver, operation -> receiver.allMatch(tested(operation, predicate)));
    }

    /**
     * Weaves {@code Stream.noneMatch}, as {@link #streamAnyMatch}.
     *
     * @param receiver  the stream
     * @param predicate the test
     * @return whether no element passed
     * @since 1.14.2
     */
    public static boolean streamNoneMatch(Stream<Object> receiver, Predicate<Object> predicate) {
        Objects.requireNonNull(predicate);
        return parallelTerminal(receiver, operation -> receiver.noneMatch(tested(operation, predicate)));
    }

    private static Predicate<Object> tested(@Nullable ParallelForEach operation, Predicate<Object> predicate) {
        return operation == null ? predicate
                : value -> inElement(operation, () -> predicate.test(value));
    }

    /**
     * Weaves {@code Stream.toList()}: the pipeline's woven stages run as its elements.
     *
     * @param receiver the stream
     * @return the elements
     * @since 1.14.2
     */
    public static List<Object> streamToList(Stream<Object> receiver) {
        return parallelTerminal(receiver, operation -> receiver.toList());
    }

    /**
     * Weaves {@code Stream.toArray()}, as {@link #streamToList}.
     *
     * @param receiver the stream
     * @return the elements
     * @since 1.14.2
     */
    public static Object[] streamToArray(Stream<Object> receiver) {
        return parallelTerminal(receiver, operation -> receiver.toArray());
    }

    /**
     * Weaves {@code Stream.toArray(IntFunction)}, as {@link #streamToList}; the generator is the
     * array constructor nearly always and is left as it is.
     *
     * @param receiver  the stream
     * @param generator makes the array
     * @return the elements
     * @since 1.14.2
     */
    public static Object[] streamToArray(Stream<Object> receiver, IntFunction<Object[]> generator) {
        Objects.requireNonNull(generator);
        return parallelTerminal(receiver, operation -> receiver.toArray(generator));
    }

    /**
     * Weaves {@code Stream.count()}, as {@link #streamToList}.
     *
     * @param receiver the stream
     * @return how many elements
     * @since 1.14.2
     */
    public static long streamCount(Stream<Object> receiver) {
        return parallelTerminal(receiver, operation -> receiver.count());
    }

    /**
     * Weaves {@code Stream.findFirst()}, as {@link #streamToList}.
     *
     * @param receiver the stream
     * @return the first element, if any
     * @since 1.14.2
     */
    public static Optional<Object> streamFindFirst(Stream<Object> receiver) {
        return parallelTerminal(receiver, operation -> receiver.findFirst());
    }

    /**
     * Weaves {@code Stream.findAny()}, as {@link #streamToList}.
     *
     * @param receiver the stream
     * @return some element, if any
     * @since 1.14.2
     */
    public static Optional<Object> streamFindAny(Stream<Object> receiver) {
        return parallelTerminal(receiver, operation -> receiver.findAny());
    }

    /**
     * Weaves {@code IntStream.forEach}, as {@link #streamForEach}.
     *
     * @param receiver the stream
     * @param action   what to run for each element
     * @since 1.14.1
     */
    public static void intStreamForEach(IntStream receiver, IntConsumer action) {
        Objects.requireNonNull(action);
        parallelTerminal(receiver, operation -> {
            receiver.forEach(operation == null ? action
                    : value -> operation.element(() -> action.accept(value)));
            return null;
        });
    }

    /**
     * Weaves {@code LongStream.forEach}, as {@link #streamForEach}.
     *
     * @param receiver the stream
     * @param action   what to run for each element
     * @since 1.14.1
     */
    public static void longStreamForEach(LongStream receiver, LongConsumer action) {
        Objects.requireNonNull(action);
        parallelTerminal(receiver, operation -> {
            receiver.forEach(operation == null ? action
                    : value -> operation.element(() -> action.accept(value)));
            return null;
        });
    }

    /**
     * Weaves {@code DoubleStream.forEach}, as {@link #streamForEach}.
     *
     * @param receiver the stream
     * @param action   what to run for each element
     * @since 1.14.1
     */
    public static void doubleStreamForEach(DoubleStream receiver, DoubleConsumer action) {
        Objects.requireNonNull(action);
        parallelTerminal(receiver, operation -> {
            receiver.forEach(operation == null ? action
                    : value -> operation.element(() -> action.accept(value)));
            return null;
        });
    }

    // --- Stages that run no lambda, and the remaining lambda stages (#1172) ---------------------

    /**
     * Weaves {@code Stream.sorted}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream
     * @since 1.14.2
     */
    public static Stream<Object> streamSorted(Stream<Object> receiver) {
        ControlledSchedule.point();
        Stream<Object> result = receiver.sorted();
        return sortedStage(receiver, result);
    }

    /**
     * Weaves {@code Stream.distinct}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream
     * @since 1.14.2
     */
    public static Stream<Object> streamDistinct(Stream<Object> receiver) {
        ControlledSchedule.point();
        Stream<Object> result = receiver.distinct();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code Stream.limit}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @param maxSize how many to keep
     * @return the stream
     * @since 1.14.2
     */
    public static Stream<Object> streamLimit(Stream<Object> receiver, long maxSize) {
        ControlledSchedule.point();
        Stream<Object> result = receiver.limit(maxSize);
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code Stream.skip}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @param n how many to drop
     * @return the stream
     * @since 1.14.2
     */
    public static Stream<Object> streamSkip(Stream<Object> receiver, long n) {
        ControlledSchedule.point();
        Stream<Object> result = receiver.skip(n);
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code Stream.parallel}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream; declared by {@code BaseStream}, so the call site expects one
     * @since 1.14.2
     */
    public static BaseStream<?, ?> streamParallel(Stream<Object> receiver) {
        ControlledSchedule.point();
        BaseStream<?, ?> result = receiver.parallel();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code Stream.sequential}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream; declared by {@code BaseStream}, so the call site expects one
     * @since 1.14.2
     */
    public static BaseStream<?, ?> streamSequential(Stream<Object> receiver) {
        ControlledSchedule.point();
        BaseStream<?, ?> result = receiver.sequential();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code Stream.unordered}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream; declared by {@code BaseStream}, so the call site expects one
     * @since 1.14.2
     */
    public static BaseStream<?, ?> streamUnordered(Stream<Object> receiver) {
        ControlledSchedule.point();
        BaseStream<?, ?> result = receiver.unordered();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code Stream.sorted}: the comparator runs as a combine, since a parallel sort compares elements other subtasks produced.
     *
     * @param receiver the stream
     * @param comparator orders two elements; the sort calls it on pool workers
     * @return the stream it returns
     * @since 1.14.2
     */
    public static Stream<Object> streamSorted(Stream<Object> receiver, Comparator<Object> comparator) {
        Objects.requireNonNull(comparator);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.sorted(comparator);
        }
        StageSlot slot = new StageSlot(true);
        return staged(receiver, receiver.sorted((value, other) -> slot.combine(() -> comparator.compare(value, other))), slot);
    }

    /**
     * Weaves {@code Stream.flatMap}: the mapper runs as an element; the stream it returns is consumed inside that element.
     *
     * @param receiver the stream
     * @param mapper the lambda given to each element
     * @return the stream it returns
     * @since 1.14.2
     */
    public static Stream<Object> streamFlatMap(Stream<Object> receiver, Function<Object, Stream<Object>> mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.flatMap(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.flatMap(value -> slot.element(() -> mapper.apply(value))), slot);
    }

    /**
     * Weaves {@code Stream.mapMulti}: the mapper runs as an element, and the values it passes on
     * go downstream inside it (#1172).
     *
     * @param receiver the stream
     * @param mapper   the function given each element and the sink for what it maps to
     * @return the stream it returns
     * @since 1.14.3
     */
    public static Stream<Object> streamMapMulti(Stream<Object> receiver, BiConsumer<Object, Consumer<Object>> mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapMulti(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.<Object>mapMulti((value, sink) -> slot.element(() -> {
            mapper.accept(value, sink);
            return null;
        })), slot);
    }

    /**
     * Weaves {@code Stream.mapMultiToInt}, as {@link #streamMapMulti}.
     *
     * @param receiver the stream
     * @param mapper   the function given each element and the sink for what it maps to
     * @return the stream it returns
     * @since 1.14.3
     */
    public static IntStream streamMapMultiToInt(Stream<Object> receiver, BiConsumer<Object, IntConsumer> mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapMultiToInt(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.mapMultiToInt((value, sink) -> slot.element(() -> {
            mapper.accept(value, sink);
            return null;
        })), slot);
    }

    /**
     * Weaves {@code Stream.mapMultiToLong}, as {@link #streamMapMulti}.
     *
     * @param receiver the stream
     * @param mapper   the function given each element and the sink for what it maps to
     * @return the stream it returns
     * @since 1.14.3
     */
    public static LongStream streamMapMultiToLong(Stream<Object> receiver, BiConsumer<Object, LongConsumer> mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapMultiToLong(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.mapMultiToLong((value, sink) -> slot.element(() -> {
            mapper.accept(value, sink);
            return null;
        })), slot);
    }

    /**
     * Weaves {@code Stream.mapMultiToDouble}, as {@link #streamMapMulti}.
     *
     * @param receiver the stream
     * @param mapper   the function given each element and the sink for what it maps to
     * @return the stream it returns
     * @since 1.14.3
     */
    public static DoubleStream streamMapMultiToDouble(Stream<Object> receiver,
                                                      BiConsumer<Object, DoubleConsumer> mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapMultiToDouble(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.mapMultiToDouble((value, sink) -> slot.element(() -> {
            mapper.accept(value, sink);
            return null;
        })), slot);
    }

    /**
     * Weaves {@code IntStream.mapMulti}, as {@link #streamMapMulti}.
     *
     * @param receiver the stream
     * @param mapper   the function given each element and the sink for what it maps to
     * @return the stream it returns
     * @since 1.14.3
     */
    public static IntStream intStreamMapMulti(IntStream receiver, IntStream.IntMapMultiConsumer mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapMulti(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.mapMulti((value, sink) -> slot.element(() -> {
            mapper.accept(value, sink);
            return null;
        })), slot);
    }

    /**
     * Weaves {@code LongStream.mapMulti}, as {@link #streamMapMulti}.
     *
     * @param receiver the stream
     * @param mapper   the function given each element and the sink for what it maps to
     * @return the stream it returns
     * @since 1.14.3
     */
    public static LongStream longStreamMapMulti(LongStream receiver, LongStream.LongMapMultiConsumer mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapMulti(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.mapMulti((value, sink) -> slot.element(() -> {
            mapper.accept(value, sink);
            return null;
        })), slot);
    }

    /**
     * Weaves {@code DoubleStream.mapMulti}, as {@link #streamMapMulti}.
     *
     * @param receiver the stream
     * @param mapper   the function given each element and the sink for what it maps to
     * @return the stream it returns
     * @since 1.14.3
     */
    public static DoubleStream doubleStreamMapMulti(DoubleStream receiver, DoubleStream.DoubleMapMultiConsumer mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapMulti(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.mapMulti((value, sink) -> slot.element(() -> {
            mapper.accept(value, sink);
            return null;
        })), slot);
    }

    /**
     * Weaves {@code IntStream.unordered}, which {@code IntStream} inherits from {@code BaseStream}:
     * it runs no lambda of its own and carries the woven stages behind it (#1172).
     *
     * @param receiver the stream
     * @return the stream it returns
     * @since 1.14.3
     */
    public static BaseStream<?, ?> intStreamUnordered(IntStream receiver) {
        ControlledSchedule.point();
        IntStream result = receiver.unordered();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code LongStream.unordered}, as {@link #intStreamUnordered}.
     *
     * @param receiver the stream
     * @return the stream it returns
     * @since 1.14.3
     */
    public static BaseStream<?, ?> longStreamUnordered(LongStream receiver) {
        ControlledSchedule.point();
        LongStream result = receiver.unordered();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code DoubleStream.unordered}, as {@link #intStreamUnordered}.
     *
     * @param receiver the stream
     * @return the stream it returns
     * @since 1.14.3
     */
    public static BaseStream<?, ?> doubleStreamUnordered(DoubleStream receiver) {
        ControlledSchedule.point();
        DoubleStream result = receiver.unordered();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code Stream.onClose}: the close handler runs at {@code close()}, not in the
     * pipeline, so it carries the woven stages behind it like a stage with no lambda (#1172).
     *
     * @param receiver     the stream
     * @param closeHandler what {@code close()} runs
     * @return the stream it returns
     * @since 1.14.3
     */
    public static BaseStream<?, ?> streamOnClose(Stream<Object> receiver, Runnable closeHandler) {
        Objects.requireNonNull(closeHandler);
        ControlledSchedule.point();
        Stream<Object> result = receiver.onClose(closeHandler);
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code IntStream.onClose}, as {@link #streamOnClose}.
     *
     * @param receiver     the stream
     * @param closeHandler what {@code close()} runs
     * @return the stream it returns
     * @since 1.14.3
     */
    public static BaseStream<?, ?> intStreamOnClose(IntStream receiver, Runnable closeHandler) {
        Objects.requireNonNull(closeHandler);
        ControlledSchedule.point();
        IntStream result = receiver.onClose(closeHandler);
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code LongStream.onClose}, as {@link #streamOnClose}.
     *
     * @param receiver     the stream
     * @param closeHandler what {@code close()} runs
     * @return the stream it returns
     * @since 1.14.3
     */
    public static BaseStream<?, ?> longStreamOnClose(LongStream receiver, Runnable closeHandler) {
        Objects.requireNonNull(closeHandler);
        ControlledSchedule.point();
        LongStream result = receiver.onClose(closeHandler);
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code DoubleStream.onClose}, as {@link #streamOnClose}.
     *
     * @param receiver     the stream
     * @param closeHandler what {@code close()} runs
     * @return the stream it returns
     * @since 1.14.3
     */
    public static BaseStream<?, ?> doubleStreamOnClose(DoubleStream receiver, Runnable closeHandler) {
        Objects.requireNonNull(closeHandler);
        ControlledSchedule.point();
        DoubleStream result = receiver.onClose(closeHandler);
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * The woven stages of a pipeline ended by {@code iterator()} (#1172). The pipeline runs a little
     * at a time, inside the caller's {@code hasNext} and {@code next}, and each of those returns
     * only once the work it started is done: a stateful stage such as {@code sorted} evaluates
     * everything upstream, in parallel, inside the first one. So each call lends the stages a fresh
     * {@link ParallelForEach}, which orders the elements after the caller's writes so far, and
     * joins it when the call returns, which orders the caller after them.
     */
    private static final class LentPipeline {
        private final List<StageSlot> stages;

        /** The calls in progress; more than one only for a spliterator's splits on several threads. */
        private int active;

        LentPipeline(List<StageSlot> stages) {
            this.stages = stages;
        }

        /**
         * Runs {@code step} with the stages lent a fresh operation, when no other call on this
         * pipeline is in progress. A spliterator's splits may be traversed on several threads at
         * once (#1240), and one operation lent to two callers would order the helpers after only the
         * first caller's writes: a read of the second caller's write on a helper would be reported
         * as a race. So while calls overlap the stages are lent to nobody, and their helpers' work is
         * dropped as before, a miss rather than a false finding; the next call alone lends again.
         */
        <T> T call(Supplier<T> step) {
            return call(operation -> step.get());
        }

        /**
         * {@link #call(Supplier)}, handing {@code step} the operation it lent, or {@code null} when it
         * lent none, so a spliterator can order its action after the helpers before running it: the
         * action runs inside the call, where an iterator's {@code next} returns only after it (#1240).
         */
        <T> T call(Function<@Nullable ParallelForEach, T> step) {
            if (AsyncTestContext.agentContext() == null) {
                return step.apply(null);
            }
            ParallelForEach parallel = null;
            synchronized (this) {
                active++;
                if (active == 1) {
                    parallel = new ParallelForEach(stages);
                    ParallelForEach lent = parallel;
                    stages.forEach(slot -> slot.operation = lent);
                } else {
                    stages.forEach(slot -> slot.operation = null);
                }
            }
            try {
                return step.apply(parallel);
            } finally {
                synchronized (this) {
                    active--;
                    if (active == 0) {
                        stages.forEach(slot -> slot.operation = null);
                    }
                }
                if (parallel != null) {
                    parallel.joined();
                }
            }
        }

        /** {@return the woven stages behind {@code receiver} to lend, or {@code null} to iterate it as it was} */
        static @Nullable LentPipeline of(BaseStream<?, ?> receiver) {
            List<StageSlot> stages = PIPELINES.remove(receiver);
            return stages == null || !receiver.isParallel() || AsyncTestContext.agentContext() == null
                    ? null : new LentPipeline(stages);
        }
    }

    /**
     * Weaves {@code Stream.iterator()}: see {@link LentPipeline}. A sequential pipeline, one with no
     * woven stage, or one outside a run is iterated as it was.
     *
     * @param receiver the stream
     * @return the iterator over its elements
     * @since 1.14.3
     */
    public static Iterator<Object> streamIterator(Stream<Object> receiver) {
        ControlledSchedule.point();
        LentPipeline lent = LentPipeline.of(receiver);
        Iterator<Object> elements = receiver.iterator();
        if (lent == null) {
            return elements;
        }
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                return lent.call(elements::hasNext);
            }

            @Override
            @SuppressFBWarnings(value = "IT_NO_SUCH_ELEMENT",
                    justification = "the stream's own iterator throws it, inside the lent call")
            public Object next() {
                return lent.call(elements::next);
            }
        };
    }

    /**
     * Weaves {@code IntStream.iterator()}, as {@link #streamIterator}.
     *
     * @param receiver the stream
     * @return the iterator over its elements
     * @since 1.14.3
     */
    public static PrimitiveIterator.OfInt intStreamIterator(IntStream receiver) {
        ControlledSchedule.point();
        LentPipeline lent = LentPipeline.of(receiver);
        PrimitiveIterator.OfInt elements = receiver.iterator();
        if (lent == null) {
            return elements;
        }
        return new PrimitiveIterator.OfInt() {
            @Override
            public boolean hasNext() {
                return lent.call(elements::hasNext);
            }

            @Override
            public int nextInt() {
                return lent.call(elements::nextInt);
            }
        };
    }

    /**
     * Weaves {@code LongStream.iterator()}, as {@link #streamIterator}.
     *
     * @param receiver the stream
     * @return the iterator over its elements
     * @since 1.14.3
     */
    public static PrimitiveIterator.OfLong longStreamIterator(LongStream receiver) {
        ControlledSchedule.point();
        LentPipeline lent = LentPipeline.of(receiver);
        PrimitiveIterator.OfLong elements = receiver.iterator();
        if (lent == null) {
            return elements;
        }
        return new PrimitiveIterator.OfLong() {
            @Override
            public boolean hasNext() {
                return lent.call(elements::hasNext);
            }

            @Override
            public long nextLong() {
                return lent.call(elements::nextLong);
            }
        };
    }

    /**
     * Weaves {@code DoubleStream.iterator()}, as {@link #streamIterator}.
     *
     * @param receiver the stream
     * @return the iterator over its elements
     * @since 1.14.3
     */
    public static PrimitiveIterator.OfDouble doubleStreamIterator(DoubleStream receiver) {
        ControlledSchedule.point();
        LentPipeline lent = LentPipeline.of(receiver);
        PrimitiveIterator.OfDouble elements = receiver.iterator();
        if (lent == null) {
            return elements;
        }
        return new PrimitiveIterator.OfDouble() {
            @Override
            public boolean hasNext() {
                return lent.call(elements::hasNext);
            }

            @Override
            public double nextDouble() {
                return lent.call(elements::nextDouble);
            }
        };
    }

    /**
     * Weaves {@code Stream.spliterator()} (#1240), as {@link #streamIterator} weaves
     * {@code iterator()}: each {@code tryAdvance} and {@code forEachRemaining} of the spliterator,
     * and of every split {@code trySplit} returns, lends the woven stages a fresh operation and
     * joins it when the call returns, so the thread making the call is ordered after what the
     * stages' helpers wrote. Splits traversed on several threads at once lend nothing while they
     * overlap (see {@code LentPipeline}). A sequential pipeline, one with no woven stage, or one
     * outside a run is returned as it was.
     *
     * @param receiver the stream
     * @return the spliterator over its elements
     * @since 1.15.0
     */
    public static Spliterator<Object> streamSpliterator(Stream<Object> receiver) {
        ControlledSchedule.point();
        LentPipeline lent = LentPipeline.of(receiver);
        Spliterator<Object> elements = receiver.spliterator();
        return lent == null ? elements : new LentSpliterator<>(lent, elements);
    }

    /**
     * Weaves {@code IntStream.spliterator()}, as {@link #streamSpliterator}.
     *
     * @param receiver the stream
     * @return the spliterator over its elements
     * @since 1.15.0
     */
    public static Spliterator.OfInt intStreamSpliterator(IntStream receiver) {
        ControlledSchedule.point();
        LentPipeline lent = LentPipeline.of(receiver);
        Spliterator.OfInt elements = receiver.spliterator();
        return lent == null ? elements : new LentIntSpliterator(lent, elements);
    }

    /**
     * Weaves {@code LongStream.spliterator()}, as {@link #streamSpliterator}.
     *
     * @param receiver the stream
     * @return the spliterator over its elements
     * @since 1.15.0
     */
    public static Spliterator.OfLong longStreamSpliterator(LongStream receiver) {
        ControlledSchedule.point();
        LentPipeline lent = LentPipeline.of(receiver);
        Spliterator.OfLong elements = receiver.spliterator();
        return lent == null ? elements : new LentLongSpliterator(lent, elements);
    }

    /**
     * Weaves {@code DoubleStream.spliterator()}, as {@link #streamSpliterator}.
     *
     * @param receiver the stream
     * @return the spliterator over its elements
     * @since 1.15.0
     */
    public static Spliterator.OfDouble doubleStreamSpliterator(DoubleStream receiver) {
        ControlledSchedule.point();
        LentPipeline lent = LentPipeline.of(receiver);
        Spliterator.OfDouble elements = receiver.spliterator();
        return lent == null ? elements : new LentDoubleSpliterator(lent, elements);
    }

    /**
     * A spliterator whose traversals lend a pipeline's stages the run (#1240): what it reports
     * about itself is its delegate's, and each split it returns is lent the same way.
     */
    private static class LentSpliterator<T> implements Spliterator<T> {
        final LentPipeline lent;
        private final Spliterator<T> inner;

        LentSpliterator(LentPipeline lent, Spliterator<T> inner) {
            this.lent = lent;
            this.inner = inner;
        }

        /** {@return {@code action}, ordered after the helpers of {@code operation} each time it runs} */
        static <A> Consumer<A> joining(@Nullable ParallelForEach operation, Consumer<A> action) {
            return operation == null ? action : value -> {
                operation.joined();
                action.accept(value);
            };
        }

        @Override
        public boolean tryAdvance(Consumer<? super T> action) {
            return lent.call(operation -> inner.tryAdvance(joining(operation, action)));
        }

        @Override
        public void forEachRemaining(Consumer<? super T> action) {
            lent.call(operation -> {
                inner.forEachRemaining(joining(operation, action));
                return null;
            });
        }

        /** A split of a pipeline with a stateful stage may evaluate everything upstream, so it is lent too. */
        @Override
        public @Nullable Spliterator<T> trySplit() {
            Spliterator<T> split = lent.call(inner::trySplit);
            return split == null ? null : new LentSpliterator<>(lent, split);
        }

        @Override
        public long estimateSize() {
            return inner.estimateSize();
        }

        @Override
        public long getExactSizeIfKnown() {
            return inner.getExactSizeIfKnown();
        }

        @Override
        public int characteristics() {
            return inner.characteristics();
        }

        @Override
        public @Nullable Comparator<? super T> getComparator() {
            return inner.getComparator();
        }
    }

    /** {@link LentSpliterator} for an {@code IntStream}. */
    private static final class LentIntSpliterator extends LentSpliterator<Integer> implements Spliterator.OfInt {
        private final Spliterator.OfInt ints;

        LentIntSpliterator(LentPipeline lent, Spliterator.OfInt ints) {
            super(lent, ints);
            this.ints = ints;
        }

        private static IntConsumer joining(@Nullable ParallelForEach operation, IntConsumer action) {
            return operation == null ? action : (int value) -> {
                operation.joined();
                action.accept(value);
            };
        }

        @Override
        public boolean tryAdvance(IntConsumer action) {
            return lent.call(operation -> ints.tryAdvance(joining(operation, action)));
        }

        @Override
        public void forEachRemaining(IntConsumer action) {
            lent.call(operation -> {
                ints.forEachRemaining(joining(operation, action));
                return null;
            });
        }

        @Override
        public boolean tryAdvance(Consumer<? super Integer> action) {
            return Spliterator.OfInt.super.tryAdvance(action);
        }

        @Override
        public void forEachRemaining(Consumer<? super Integer> action) {
            Spliterator.OfInt.super.forEachRemaining(action);
        }

        @Override
        public Spliterator.@Nullable OfInt trySplit() {
            Spliterator.OfInt split = lent.call(ints::trySplit);
            return split == null ? null : new LentIntSpliterator(lent, split);
        }
    }

    /** {@link LentSpliterator} for a {@code LongStream}. */
    private static final class LentLongSpliterator extends LentSpliterator<Long> implements Spliterator.OfLong {
        private final Spliterator.OfLong longs;

        LentLongSpliterator(LentPipeline lent, Spliterator.OfLong longs) {
            super(lent, longs);
            this.longs = longs;
        }

        private static LongConsumer joining(@Nullable ParallelForEach operation, LongConsumer action) {
            return operation == null ? action : (long value) -> {
                operation.joined();
                action.accept(value);
            };
        }

        @Override
        public boolean tryAdvance(LongConsumer action) {
            return lent.call(operation -> longs.tryAdvance(joining(operation, action)));
        }

        @Override
        public void forEachRemaining(LongConsumer action) {
            lent.call(operation -> {
                longs.forEachRemaining(joining(operation, action));
                return null;
            });
        }

        @Override
        public boolean tryAdvance(Consumer<? super Long> action) {
            return Spliterator.OfLong.super.tryAdvance(action);
        }

        @Override
        public void forEachRemaining(Consumer<? super Long> action) {
            Spliterator.OfLong.super.forEachRemaining(action);
        }

        @Override
        public Spliterator.@Nullable OfLong trySplit() {
            Spliterator.OfLong split = lent.call(longs::trySplit);
            return split == null ? null : new LentLongSpliterator(lent, split);
        }
    }

    /** {@link LentSpliterator} for a {@code DoubleStream}. */
    private static final class LentDoubleSpliterator extends LentSpliterator<Double> implements Spliterator.OfDouble {
        private final Spliterator.OfDouble doubles;

        LentDoubleSpliterator(LentPipeline lent, Spliterator.OfDouble doubles) {
            super(lent, doubles);
            this.doubles = doubles;
        }

        private static DoubleConsumer joining(@Nullable ParallelForEach operation, DoubleConsumer action) {
            return operation == null ? action : (double value) -> {
                operation.joined();
                action.accept(value);
            };
        }

        @Override
        public boolean tryAdvance(DoubleConsumer action) {
            return lent.call(operation -> doubles.tryAdvance(joining(operation, action)));
        }

        @Override
        public void forEachRemaining(DoubleConsumer action) {
            lent.call(operation -> {
                doubles.forEachRemaining(joining(operation, action));
                return null;
            });
        }

        @Override
        public boolean tryAdvance(Consumer<? super Double> action) {
            return Spliterator.OfDouble.super.tryAdvance(action);
        }

        @Override
        public void forEachRemaining(Consumer<? super Double> action) {
            Spliterator.OfDouble.super.forEachRemaining(action);
        }

        @Override
        public Spliterator.@Nullable OfDouble trySplit() {
            Spliterator.OfDouble split = lent.call(doubles::trySplit);
            return split == null ? null : new LentDoubleSpliterator(lent, split);
        }
    }

    /**
     * Weaves {@code Stream.takeWhile}: the predicate runs as an element.
     *
     * @param receiver the stream
     * @param predicate the lambda given to each element
     * @return the stream it returns
     * @since 1.14.2
     */
    public static Stream<Object> streamTakeWhile(Stream<Object> receiver, Predicate<Object> predicate) {
        Objects.requireNonNull(predicate);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.takeWhile(predicate);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.takeWhile(value -> slot.element(() -> predicate.test(value))), slot);
    }

    /**
     * Weaves {@code Stream.dropWhile}: the predicate runs as an element.
     *
     * @param receiver the stream
     * @param predicate the lambda given to each element
     * @return the stream it returns
     * @since 1.14.2
     */
    public static Stream<Object> streamDropWhile(Stream<Object> receiver, Predicate<Object> predicate) {
        Objects.requireNonNull(predicate);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.dropWhile(predicate);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.dropWhile(value -> slot.element(() -> predicate.test(value))), slot);
    }

    /**
     * Weaves {@code IntStream.sorted}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream
     * @since 1.14.2
     */
    public static IntStream intStreamSorted(IntStream receiver) {
        ControlledSchedule.point();
        IntStream result = receiver.sorted();
        return sortedStage(receiver, result);
    }

    /**
     * Weaves {@code IntStream.distinct}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream
     * @since 1.14.2
     */
    public static IntStream intStreamDistinct(IntStream receiver) {
        ControlledSchedule.point();
        IntStream result = receiver.distinct();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code IntStream.limit}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @param maxSize how many to keep
     * @return the stream
     * @since 1.14.2
     */
    public static IntStream intStreamLimit(IntStream receiver, long maxSize) {
        ControlledSchedule.point();
        IntStream result = receiver.limit(maxSize);
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code IntStream.skip}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @param n how many to drop
     * @return the stream
     * @since 1.14.2
     */
    public static IntStream intStreamSkip(IntStream receiver, long n) {
        ControlledSchedule.point();
        IntStream result = receiver.skip(n);
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code IntStream.parallel}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream
     * @since 1.14.2
     */
    public static IntStream intStreamParallel(IntStream receiver) {
        ControlledSchedule.point();
        IntStream result = receiver.parallel();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code IntStream.sequential}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream
     * @since 1.14.2
     */
    public static IntStream intStreamSequential(IntStream receiver) {
        ControlledSchedule.point();
        IntStream result = receiver.sequential();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code IntStream.flatMap}: the mapper runs as an element; the stream it returns is consumed inside that element.
     *
     * @param receiver the stream
     * @param mapper the lambda given to each element
     * @return the stream it returns
     * @since 1.14.2
     */
    public static IntStream intStreamFlatMap(IntStream receiver, IntFunction<IntStream> mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.flatMap(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.flatMap(value -> slot.element(() -> mapper.apply(value))), slot);
    }

    /**
     * Weaves {@code IntStream.takeWhile}: the predicate runs as an element.
     *
     * @param receiver the stream
     * @param predicate the lambda given to each element
     * @return the stream it returns
     * @since 1.14.2
     */
    public static IntStream intStreamTakeWhile(IntStream receiver, IntPredicate predicate) {
        Objects.requireNonNull(predicate);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.takeWhile(predicate);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.takeWhile(value -> slot.element(() -> predicate.test(value))), slot);
    }

    /**
     * Weaves {@code IntStream.dropWhile}: the predicate runs as an element.
     *
     * @param receiver the stream
     * @param predicate the lambda given to each element
     * @return the stream it returns
     * @since 1.14.2
     */
    public static IntStream intStreamDropWhile(IntStream receiver, IntPredicate predicate) {
        Objects.requireNonNull(predicate);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.dropWhile(predicate);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.dropWhile(value -> slot.element(() -> predicate.test(value))), slot);
    }

    /**
     * Weaves {@code IntStream.mapToLong}: the mapper runs as an element, and the stages behind it stay in the pipeline the returned {@code LongStream} ends.
     *
     * @param receiver the stream
     * @param mapper the lambda given to each element
     * @return the stream it returns
     * @since 1.14.2
     */
    public static LongStream intStreamMapToLong(IntStream receiver, IntToLongFunction mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapToLong(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.mapToLong(value -> slot.element(() -> mapper.applyAsLong(value))), slot);
    }

    /**
     * Weaves {@code IntStream.mapToDouble}: the mapper runs as an element, and the stages behind it stay in the pipeline the returned {@code DoubleStream} ends.
     *
     * @param receiver the stream
     * @param mapper the lambda given to each element
     * @return the stream it returns
     * @since 1.14.2
     */
    public static DoubleStream intStreamMapToDouble(IntStream receiver, IntToDoubleFunction mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapToDouble(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.mapToDouble(value -> slot.element(() -> mapper.applyAsDouble(value))), slot);
    }

    /**
     * Weaves {@code IntStream.asLongStream}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream
     * @since 1.14.2
     */
    public static LongStream intStreamAsLongStream(IntStream receiver) {
        ControlledSchedule.point();
        LongStream result = receiver.asLongStream();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code IntStream.asDoubleStream}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream
     * @since 1.14.2
     */
    public static DoubleStream intStreamAsDoubleStream(IntStream receiver) {
        ControlledSchedule.point();
        DoubleStream result = receiver.asDoubleStream();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code LongStream.sorted}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream
     * @since 1.14.2
     */
    public static LongStream longStreamSorted(LongStream receiver) {
        ControlledSchedule.point();
        LongStream result = receiver.sorted();
        return sortedStage(receiver, result);
    }

    /**
     * Weaves {@code LongStream.distinct}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream
     * @since 1.14.2
     */
    public static LongStream longStreamDistinct(LongStream receiver) {
        ControlledSchedule.point();
        LongStream result = receiver.distinct();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code LongStream.limit}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @param maxSize how many to keep
     * @return the stream
     * @since 1.14.2
     */
    public static LongStream longStreamLimit(LongStream receiver, long maxSize) {
        ControlledSchedule.point();
        LongStream result = receiver.limit(maxSize);
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code LongStream.skip}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @param n how many to drop
     * @return the stream
     * @since 1.14.2
     */
    public static LongStream longStreamSkip(LongStream receiver, long n) {
        ControlledSchedule.point();
        LongStream result = receiver.skip(n);
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code LongStream.parallel}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream
     * @since 1.14.2
     */
    public static LongStream longStreamParallel(LongStream receiver) {
        ControlledSchedule.point();
        LongStream result = receiver.parallel();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code LongStream.sequential}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream
     * @since 1.14.2
     */
    public static LongStream longStreamSequential(LongStream receiver) {
        ControlledSchedule.point();
        LongStream result = receiver.sequential();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code LongStream.flatMap}: the mapper runs as an element; the stream it returns is consumed inside that element.
     *
     * @param receiver the stream
     * @param mapper the lambda given to each element
     * @return the stream it returns
     * @since 1.14.2
     */
    public static LongStream longStreamFlatMap(LongStream receiver, LongFunction<LongStream> mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.flatMap(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.flatMap(value -> slot.element(() -> mapper.apply(value))), slot);
    }

    /**
     * Weaves {@code LongStream.takeWhile}: the predicate runs as an element.
     *
     * @param receiver the stream
     * @param predicate the lambda given to each element
     * @return the stream it returns
     * @since 1.14.2
     */
    public static LongStream longStreamTakeWhile(LongStream receiver, LongPredicate predicate) {
        Objects.requireNonNull(predicate);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.takeWhile(predicate);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.takeWhile(value -> slot.element(() -> predicate.test(value))), slot);
    }

    /**
     * Weaves {@code LongStream.dropWhile}: the predicate runs as an element.
     *
     * @param receiver the stream
     * @param predicate the lambda given to each element
     * @return the stream it returns
     * @since 1.14.2
     */
    public static LongStream longStreamDropWhile(LongStream receiver, LongPredicate predicate) {
        Objects.requireNonNull(predicate);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.dropWhile(predicate);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.dropWhile(value -> slot.element(() -> predicate.test(value))), slot);
    }

    /**
     * Weaves {@code LongStream.mapToInt}: the mapper runs as an element, and the stages behind it stay in the pipeline the returned {@code IntStream} ends.
     *
     * @param receiver the stream
     * @param mapper the lambda given to each element
     * @return the stream it returns
     * @since 1.14.2
     */
    public static IntStream longStreamMapToInt(LongStream receiver, LongToIntFunction mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapToInt(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.mapToInt(value -> slot.element(() -> mapper.applyAsInt(value))), slot);
    }

    /**
     * Weaves {@code LongStream.mapToDouble}: the mapper runs as an element, and the stages behind it stay in the pipeline the returned {@code DoubleStream} ends.
     *
     * @param receiver the stream
     * @param mapper the lambda given to each element
     * @return the stream it returns
     * @since 1.14.2
     */
    public static DoubleStream longStreamMapToDouble(LongStream receiver, LongToDoubleFunction mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapToDouble(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.mapToDouble(value -> slot.element(() -> mapper.applyAsDouble(value))), slot);
    }

    /**
     * Weaves {@code LongStream.asDoubleStream}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream
     * @since 1.14.2
     */
    public static DoubleStream longStreamAsDoubleStream(LongStream receiver) {
        ControlledSchedule.point();
        DoubleStream result = receiver.asDoubleStream();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code DoubleStream.sorted}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream
     * @since 1.14.2
     */
    public static DoubleStream doubleStreamSorted(DoubleStream receiver) {
        ControlledSchedule.point();
        DoubleStream result = receiver.sorted();
        return sortedStage(receiver, result);
    }

    /**
     * Weaves {@code DoubleStream.distinct}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream
     * @since 1.14.2
     */
    public static DoubleStream doubleStreamDistinct(DoubleStream receiver) {
        ControlledSchedule.point();
        DoubleStream result = receiver.distinct();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code DoubleStream.limit}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @param maxSize how many to keep
     * @return the stream
     * @since 1.14.2
     */
    public static DoubleStream doubleStreamLimit(DoubleStream receiver, long maxSize) {
        ControlledSchedule.point();
        DoubleStream result = receiver.limit(maxSize);
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code DoubleStream.skip}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @param n how many to drop
     * @return the stream
     * @since 1.14.2
     */
    public static DoubleStream doubleStreamSkip(DoubleStream receiver, long n) {
        ControlledSchedule.point();
        DoubleStream result = receiver.skip(n);
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code DoubleStream.parallel}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream
     * @since 1.14.2
     */
    public static DoubleStream doubleStreamParallel(DoubleStream receiver) {
        ControlledSchedule.point();
        DoubleStream result = receiver.parallel();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code DoubleStream.sequential}: it runs no lambda of its own and carries the woven stages behind
     * it to the stream it returns, so the terminal operation still lends them the run.
     *
     * @param receiver the stream
     * @return the stream
     * @since 1.14.2
     */
    public static DoubleStream doubleStreamSequential(DoubleStream receiver) {
        ControlledSchedule.point();
        DoubleStream result = receiver.sequential();
        return AsyncTestContext.agentContext() == null ? result : staged(receiver, result, null);
    }

    /**
     * Weaves {@code DoubleStream.flatMap}: the mapper runs as an element; the stream it returns is consumed inside that element.
     *
     * @param receiver the stream
     * @param mapper the lambda given to each element
     * @return the stream it returns
     * @since 1.14.2
     */
    public static DoubleStream doubleStreamFlatMap(DoubleStream receiver, DoubleFunction<DoubleStream> mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.flatMap(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.flatMap(value -> slot.element(() -> mapper.apply(value))), slot);
    }

    /**
     * Weaves {@code DoubleStream.takeWhile}: the predicate runs as an element.
     *
     * @param receiver the stream
     * @param predicate the lambda given to each element
     * @return the stream it returns
     * @since 1.14.2
     */
    public static DoubleStream doubleStreamTakeWhile(DoubleStream receiver, DoublePredicate predicate) {
        Objects.requireNonNull(predicate);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.takeWhile(predicate);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.takeWhile(value -> slot.element(() -> predicate.test(value))), slot);
    }

    /**
     * Weaves {@code DoubleStream.dropWhile}: the predicate runs as an element.
     *
     * @param receiver the stream
     * @param predicate the lambda given to each element
     * @return the stream it returns
     * @since 1.14.2
     */
    public static DoubleStream doubleStreamDropWhile(DoubleStream receiver, DoublePredicate predicate) {
        Objects.requireNonNull(predicate);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.dropWhile(predicate);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.dropWhile(value -> slot.element(() -> predicate.test(value))), slot);
    }

    /**
     * Weaves {@code DoubleStream.mapToInt}: the mapper runs as an element, and the stages behind it stay in the pipeline the returned {@code IntStream} ends.
     *
     * @param receiver the stream
     * @param mapper the lambda given to each element
     * @return the stream it returns
     * @since 1.14.2
     */
    public static IntStream doubleStreamMapToInt(DoubleStream receiver, DoubleToIntFunction mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapToInt(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.mapToInt(value -> slot.element(() -> mapper.applyAsInt(value))), slot);
    }

    /**
     * Weaves {@code DoubleStream.mapToLong}: the mapper runs as an element, and the stages behind it stay in the pipeline the returned {@code LongStream} ends.
     *
     * @param receiver the stream
     * @param mapper the lambda given to each element
     * @return the stream it returns
     * @since 1.14.2
     */
    public static LongStream doubleStreamMapToLong(DoubleStream receiver, DoubleToLongFunction mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapToLong(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.mapToLong(value -> slot.element(() -> mapper.applyAsLong(value))), slot);
    }

    // --- Primitive streams, and the bridges between them and a Stream (#1172) ------------------

    /**
     * Weaves {@code Stream.mapToInt}, as {@link #streamMap}; the stages behind it stay in the
     * pipeline the returned {@code IntStream} ends.
     *
     * @param receiver the stream
     * @param mapper   the function given to each element
     * @return the mapped stream
     * @since 1.14.2
     */
    public static IntStream streamMapToInt(Stream<Object> receiver, ToIntFunction<Object> mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapToInt(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.mapToInt(value -> slot.element(() -> mapper.applyAsInt(value))), slot);
    }

    /**
     * Weaves {@code Stream.mapToLong}, as {@link #streamMap}; the stages behind it stay in the
     * pipeline the returned {@code LongStream} ends.
     *
     * @param receiver the stream
     * @param mapper   the function given to each element
     * @return the mapped stream
     * @since 1.14.2
     */
    public static LongStream streamMapToLong(Stream<Object> receiver, ToLongFunction<Object> mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapToLong(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.mapToLong(value -> slot.element(() -> mapper.applyAsLong(value))), slot);
    }

    /**
     * Weaves {@code Stream.mapToDouble}, as {@link #streamMap}; the stages behind it stay in the
     * pipeline the returned {@code DoubleStream} ends.
     *
     * @param receiver the stream
     * @param mapper   the function given to each element
     * @return the mapped stream
     * @since 1.14.2
     */
    public static DoubleStream streamMapToDouble(Stream<Object> receiver, ToDoubleFunction<Object> mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapToDouble(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.mapToDouble(value -> slot.element(() -> mapper.applyAsDouble(value))), slot);
    }

    /**
     * Weaves {@code IntStream.map}, as {@link #streamMap}: the operator waits in a slot the
     * terminal operation lends the run to.
     *
     * @param receiver the stream
     * @param mapper   the operator given to each element
     * @return the mapped stream
     * @since 1.14.2
     */
    public static IntStream intStreamMap(IntStream receiver, IntUnaryOperator mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.map(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.map(value -> slot.element(() -> mapper.applyAsInt(value))), slot);
    }

    /**
     * Weaves {@code IntStream.filter}, as {@link #streamFilter}.
     *
     * @param receiver  the stream
     * @param predicate what keeps an element
     * @return the filtered stream
     * @since 1.14.2
     */
    public static IntStream intStreamFilter(IntStream receiver, IntPredicate predicate) {
        Objects.requireNonNull(predicate);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.filter(predicate);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.filter(value -> slot.element(() -> predicate.test(value))), slot);
    }

    /**
     * Weaves {@code IntStream.peek}, as {@link #streamPeek}.
     *
     * @param receiver the stream
     * @param action   what to run for each element as it passes
     * @return the peeked stream
     * @since 1.14.2
     */
    public static IntStream intStreamPeek(IntStream receiver, IntConsumer action) {
        Objects.requireNonNull(action);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.peek(action);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.peek(value -> slot.element(() -> {
            action.accept(value);
            return null;
        })), slot);
    }

    /**
     * Weaves {@code IntStream.mapToObj}, as {@link #streamMap}; the stages behind it stay in the
     * pipeline the returned {@code Stream} ends.
     *
     * @param receiver the stream
     * @param mapper   the function given to each element
     * @return the mapped stream
     * @since 1.14.2
     */
    public static Stream<Object> intStreamMapToObj(IntStream receiver, IntFunction<Object> mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapToObj(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.mapToObj(value -> slot.element(() -> mapper.apply(value))), slot);
    }

    /**
     * Weaves {@code IntStream.boxed}: it adds no lambda of its own, and carries the stages behind it to
     * the {@code Stream} it returns, so a woven {@code Stream} terminal operation still lends them
     * the run.
     *
     * @param receiver the stream
     * @return the elements as {@code Integer}
     * @since 1.14.2
     */
    @SuppressWarnings("unchecked")
    public static Stream<Object> intStreamBoxed(IntStream receiver) {
        ControlledSchedule.point();
        Stream<Object> boxed = (Stream<Object>) (Stream<?>) receiver.boxed();
        return AsyncTestContext.agentContext() == null ? boxed : staged(receiver, boxed, null);
    }

    /**
     * Weaves {@code IntStream.forEachOrdered}, as {@link #streamForEachOrdered}.
     *
     * @param receiver the stream
     * @param action   what to run for each element, in encounter order
     * @since 1.14.2
     */
    public static void intStreamForEachOrdered(IntStream receiver, IntConsumer action) {
        Objects.requireNonNull(action);
        parallelTerminal(receiver, operation -> {
            receiver.forEachOrdered(operation == null ? action
                    : value -> operation.ordered(() -> action.accept(value)));
            return null;
        });
    }

    /**
     * Weaves {@code IntStream.reduce(int, IntBinaryOperator)}: the operator runs as a combine, since it
     * also merges partial results other subtasks built ({@link ParallelForEach#combined}).
     *
     * @param receiver the stream
     * @param identity the identity value
     * @param operator combines two values
     * @return the reduction
     * @since 1.14.2
     */
    public static int intStreamReduce(IntStream receiver, int identity, IntBinaryOperator operator) {
        Objects.requireNonNull(operator);
        return parallelTerminal(receiver, operation -> receiver.reduce(identity, intStreamCombined(operation, operator)));
    }

    /**
     * Weaves {@code IntStream.reduce(IntBinaryOperator)}, as the reduce with an identity.
     *
     * @param receiver the stream
     * @param operator combines two values
     * @return the reduction, if any element
     * @since 1.14.2
     */
    public static OptionalInt intStreamReduce(IntStream receiver, IntBinaryOperator operator) {
        Objects.requireNonNull(operator);
        return parallelTerminal(receiver, operation -> receiver.reduce(intStreamCombined(operation, operator)));
    }

    private static IntBinaryOperator intStreamCombined(@Nullable ParallelForEach operation, IntBinaryOperator operator) {
        return operation == null ? operator
                : (left, right) -> inCombine(operation, () -> operator.applyAsInt(left, right));
    }

    /**
     * Weaves {@code IntStream.collect}: supplier and accumulator run as elements, and the combiner,
     * which merges containers other subtasks filled, as a combine.
     *
     * @param receiver    the stream
     * @param supplier    makes a container
     * @param accumulator adds an element to one
     * @param combiner    merges two
     * @return the container
     * @since 1.14.2
     */
    public static Object intStreamCollect(IntStream receiver, Supplier<Object> supplier,
                                       ObjIntConsumer<Object> accumulator,
                                       BiConsumer<Object, Object> combiner) {
        Objects.requireNonNull(supplier);
        Objects.requireNonNull(accumulator);
        Objects.requireNonNull(combiner);
        return parallelTerminal(receiver, operation -> operation == null
                ? receiver.collect(supplier, accumulator, combiner)
                : receiver.collect(() -> inElement(operation, supplier),
                        (container, value) -> inElement(operation, () -> {
                            accumulator.accept(container, value);
                            return null;
                        }),
                        (left, right) -> inCombine(operation, () -> {
                            combiner.accept(left, right);
                            return null;
                        })));
    }

    /**
     * Weaves {@code IntStream.anyMatch}: the predicate runs as an element.
     *
     * @param receiver  the stream
     * @param predicate the test
     * @return whether any element passed
     * @since 1.14.2
     */
    public static boolean intStreamAnyMatch(IntStream receiver, IntPredicate predicate) {
        Objects.requireNonNull(predicate);
        return parallelTerminal(receiver, operation -> receiver.anyMatch(operation == null ? predicate
                : value -> inElement(operation, () -> predicate.test(value))));
    }

    /**
     * Weaves {@code IntStream.allMatch}: the predicate runs as an element.
     *
     * @param receiver  the stream
     * @param predicate the test
     * @return whether every element passed
     * @since 1.14.2
     */
    public static boolean intStreamAllMatch(IntStream receiver, IntPredicate predicate) {
        Objects.requireNonNull(predicate);
        return parallelTerminal(receiver, operation -> receiver.allMatch(operation == null ? predicate
                : value -> inElement(operation, () -> predicate.test(value))));
    }

    /**
     * Weaves {@code IntStream.noneMatch}: the predicate runs as an element.
     *
     * @param receiver  the stream
     * @param predicate the test
     * @return whether no element passed
     * @since 1.14.2
     */
    public static boolean intStreamNoneMatch(IntStream receiver, IntPredicate predicate) {
        Objects.requireNonNull(predicate);
        return parallelTerminal(receiver, operation -> receiver.noneMatch(operation == null ? predicate
                : value -> inElement(operation, () -> predicate.test(value))));
    }

    /**
     * Weaves {@code IntStream.sum()}: the pipeline's woven stages run as its elements, and the caller is ordered after them once it returns.
     *
     * @param receiver the stream
     * @return the sum of the elements
     * @since 1.14.2
     */
    public static int intStreamSum(IntStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.sum());
    }

    /**
     * Weaves {@code IntStream.count()}, as {@link #intStreamSum}.
     *
     * @param receiver the stream
     * @return how many elements
     * @since 1.14.2
     */
    public static long intStreamCount(IntStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.count());
    }

    /**
     * Weaves {@code IntStream.average()}, as {@link #intStreamSum}.
     *
     * @param receiver the stream
     * @return the mean, if any element
     * @since 1.14.2
     */
    public static OptionalDouble intStreamAverage(IntStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.average());
    }

    /**
     * Weaves {@code IntStream.min()}, as {@link #intStreamSum}.
     *
     * @param receiver the stream
     * @return the least, if any element
     * @since 1.14.2
     */
    public static OptionalInt intStreamMin(IntStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.min());
    }

    /**
     * Weaves {@code IntStream.max()}, as {@link #intStreamSum}.
     *
     * @param receiver the stream
     * @return the greatest, if any element
     * @since 1.14.2
     */
    public static OptionalInt intStreamMax(IntStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.max());
    }

    /**
     * Weaves {@code IntStream.summaryStatistics()}, as {@link #intStreamSum}.
     *
     * @param receiver the stream
     * @return count, sum, least, greatest and mean
     * @since 1.14.2
     */
    public static IntSummaryStatistics intStreamSummaryStatistics(IntStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.summaryStatistics());
    }

    /**
     * Weaves {@code IntStream.toArray()}, as {@link #intStreamSum}.
     *
     * @param receiver the stream
     * @return the elements
     * @since 1.14.2
     */
    public static int[] intStreamToArray(IntStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.toArray());
    }

    /**
     * Weaves {@code IntStream.findFirst()}, as {@link #intStreamSum}.
     *
     * @param receiver the stream
     * @return the first element, if any
     * @since 1.14.2
     */
    public static OptionalInt intStreamFindFirst(IntStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.findFirst());
    }

    /**
     * Weaves {@code IntStream.findAny()}, as {@link #intStreamSum}.
     *
     * @param receiver the stream
     * @return some element, if any
     * @since 1.14.2
     */
    public static OptionalInt intStreamFindAny(IntStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.findAny());
    }

    /**
     * Weaves {@code LongStream.map}, as {@link #intStreamMap}: the operator waits in a slot the
     * terminal operation lends the run to.
     *
     * @param receiver the stream
     * @param mapper   the operator given to each element
     * @return the mapped stream
     * @since 1.14.2
     */
    public static LongStream longStreamMap(LongStream receiver, LongUnaryOperator mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.map(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.map(value -> slot.element(() -> mapper.applyAsLong(value))), slot);
    }

    /**
     * Weaves {@code LongStream.filter}, as {@link #intStreamFilter}.
     *
     * @param receiver  the stream
     * @param predicate what keeps an element
     * @return the filtered stream
     * @since 1.14.2
     */
    public static LongStream longStreamFilter(LongStream receiver, LongPredicate predicate) {
        Objects.requireNonNull(predicate);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.filter(predicate);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.filter(value -> slot.element(() -> predicate.test(value))), slot);
    }

    /**
     * Weaves {@code LongStream.peek}, as {@link #intStreamPeek}.
     *
     * @param receiver the stream
     * @param action   what to run for each element as it passes
     * @return the peeked stream
     * @since 1.14.2
     */
    public static LongStream longStreamPeek(LongStream receiver, LongConsumer action) {
        Objects.requireNonNull(action);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.peek(action);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.peek(value -> slot.element(() -> {
            action.accept(value);
            return null;
        })), slot);
    }

    /**
     * Weaves {@code LongStream.mapToObj}, as {@link #intStreamMapToObj}; the stages behind it stay in the
     * pipeline the returned {@code Stream} ends.
     *
     * @param receiver the stream
     * @param mapper   the function given to each element
     * @return the mapped stream
     * @since 1.14.2
     */
    public static Stream<Object> longStreamMapToObj(LongStream receiver, LongFunction<Object> mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapToObj(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.mapToObj(value -> slot.element(() -> mapper.apply(value))), slot);
    }

    /**
     * Weaves {@code LongStream.boxed}: it adds no lambda of its own, and carries the stages behind it to
     * the {@code Stream} it returns, so a woven {@code Stream} terminal operation still lends them
     * the run.
     *
     * @param receiver the stream
     * @return the elements as {@code Long}
     * @since 1.14.2
     */
    @SuppressWarnings("unchecked")
    public static Stream<Object> longStreamBoxed(LongStream receiver) {
        ControlledSchedule.point();
        Stream<Object> boxed = (Stream<Object>) (Stream<?>) receiver.boxed();
        return AsyncTestContext.agentContext() == null ? boxed : staged(receiver, boxed, null);
    }

    /**
     * Weaves {@code LongStream.forEachOrdered}, as {@link #intStreamForEachOrdered}.
     *
     * @param receiver the stream
     * @param action   what to run for each element, in encounter order
     * @since 1.14.2
     */
    public static void longStreamForEachOrdered(LongStream receiver, LongConsumer action) {
        Objects.requireNonNull(action);
        parallelTerminal(receiver, operation -> {
            receiver.forEachOrdered(operation == null ? action
                    : value -> operation.ordered(() -> action.accept(value)));
            return null;
        });
    }

    /**
     * Weaves {@code LongStream.reduce(long, LongBinaryOperator)}: the operator runs as a combine, since it
     * also merges partial results other subtasks built ({@link ParallelForEach#combined}).
     *
     * @param receiver the stream
     * @param identity the identity value
     * @param operator combines two values
     * @return the reduction
     * @since 1.14.2
     */
    public static long longStreamReduce(LongStream receiver, long identity, LongBinaryOperator operator) {
        Objects.requireNonNull(operator);
        return parallelTerminal(receiver, operation -> receiver.reduce(identity, longStreamCombined(operation, operator)));
    }

    /**
     * Weaves {@code LongStream.reduce(LongBinaryOperator)}, as the reduce with an identity.
     *
     * @param receiver the stream
     * @param operator combines two values
     * @return the reduction, if any element
     * @since 1.14.2
     */
    public static OptionalLong longStreamReduce(LongStream receiver, LongBinaryOperator operator) {
        Objects.requireNonNull(operator);
        return parallelTerminal(receiver, operation -> receiver.reduce(longStreamCombined(operation, operator)));
    }

    private static LongBinaryOperator longStreamCombined(@Nullable ParallelForEach operation, LongBinaryOperator operator) {
        return operation == null ? operator
                : (left, right) -> inCombine(operation, () -> operator.applyAsLong(left, right));
    }

    /**
     * Weaves {@code LongStream.collect}: supplier and accumulator run as elements, and the combiner,
     * which merges containers other subtasks filled, as a combine.
     *
     * @param receiver    the stream
     * @param supplier    makes a container
     * @param accumulator adds an element to one
     * @param combiner    merges two
     * @return the container
     * @since 1.14.2
     */
    public static Object longStreamCollect(LongStream receiver, Supplier<Object> supplier,
                                       ObjLongConsumer<Object> accumulator,
                                       BiConsumer<Object, Object> combiner) {
        Objects.requireNonNull(supplier);
        Objects.requireNonNull(accumulator);
        Objects.requireNonNull(combiner);
        return parallelTerminal(receiver, operation -> operation == null
                ? receiver.collect(supplier, accumulator, combiner)
                : receiver.collect(() -> inElement(operation, supplier),
                        (container, value) -> inElement(operation, () -> {
                            accumulator.accept(container, value);
                            return null;
                        }),
                        (left, right) -> inCombine(operation, () -> {
                            combiner.accept(left, right);
                            return null;
                        })));
    }

    /**
     * Weaves {@code LongStream.anyMatch}: the predicate runs as an element.
     *
     * @param receiver  the stream
     * @param predicate the test
     * @return whether any element passed
     * @since 1.14.2
     */
    public static boolean longStreamAnyMatch(LongStream receiver, LongPredicate predicate) {
        Objects.requireNonNull(predicate);
        return parallelTerminal(receiver, operation -> receiver.anyMatch(operation == null ? predicate
                : value -> inElement(operation, () -> predicate.test(value))));
    }

    /**
     * Weaves {@code LongStream.allMatch}: the predicate runs as an element.
     *
     * @param receiver  the stream
     * @param predicate the test
     * @return whether every element passed
     * @since 1.14.2
     */
    public static boolean longStreamAllMatch(LongStream receiver, LongPredicate predicate) {
        Objects.requireNonNull(predicate);
        return parallelTerminal(receiver, operation -> receiver.allMatch(operation == null ? predicate
                : value -> inElement(operation, () -> predicate.test(value))));
    }

    /**
     * Weaves {@code LongStream.noneMatch}: the predicate runs as an element.
     *
     * @param receiver  the stream
     * @param predicate the test
     * @return whether no element passed
     * @since 1.14.2
     */
    public static boolean longStreamNoneMatch(LongStream receiver, LongPredicate predicate) {
        Objects.requireNonNull(predicate);
        return parallelTerminal(receiver, operation -> receiver.noneMatch(operation == null ? predicate
                : value -> inElement(operation, () -> predicate.test(value))));
    }

    /**
     * Weaves {@code LongStream.sum()}: the pipeline's woven stages run as its elements, and the caller is ordered after them once it returns.
     *
     * @param receiver the stream
     * @return the sum of the elements
     * @since 1.14.2
     */
    public static long longStreamSum(LongStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.sum());
    }

    /**
     * Weaves {@code LongStream.count()}, as {@link #longStreamSum}.
     *
     * @param receiver the stream
     * @return how many elements
     * @since 1.14.2
     */
    public static long longStreamCount(LongStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.count());
    }

    /**
     * Weaves {@code LongStream.average()}, as {@link #longStreamSum}.
     *
     * @param receiver the stream
     * @return the mean, if any element
     * @since 1.14.2
     */
    public static OptionalDouble longStreamAverage(LongStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.average());
    }

    /**
     * Weaves {@code LongStream.min()}, as {@link #longStreamSum}.
     *
     * @param receiver the stream
     * @return the least, if any element
     * @since 1.14.2
     */
    public static OptionalLong longStreamMin(LongStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.min());
    }

    /**
     * Weaves {@code LongStream.max()}, as {@link #longStreamSum}.
     *
     * @param receiver the stream
     * @return the greatest, if any element
     * @since 1.14.2
     */
    public static OptionalLong longStreamMax(LongStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.max());
    }

    /**
     * Weaves {@code LongStream.summaryStatistics()}, as {@link #longStreamSum}.
     *
     * @param receiver the stream
     * @return count, sum, least, greatest and mean
     * @since 1.14.2
     */
    public static LongSummaryStatistics longStreamSummaryStatistics(LongStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.summaryStatistics());
    }

    /**
     * Weaves {@code LongStream.toArray()}, as {@link #longStreamSum}.
     *
     * @param receiver the stream
     * @return the elements
     * @since 1.14.2
     */
    public static long[] longStreamToArray(LongStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.toArray());
    }

    /**
     * Weaves {@code LongStream.findFirst()}, as {@link #longStreamSum}.
     *
     * @param receiver the stream
     * @return the first element, if any
     * @since 1.14.2
     */
    public static OptionalLong longStreamFindFirst(LongStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.findFirst());
    }

    /**
     * Weaves {@code LongStream.findAny()}, as {@link #longStreamSum}.
     *
     * @param receiver the stream
     * @return some element, if any
     * @since 1.14.2
     */
    public static OptionalLong longStreamFindAny(LongStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.findAny());
    }

    /**
     * Weaves {@code DoubleStream.map}, as {@link #intStreamMap}: the operator waits in a slot the
     * terminal operation lends the run to.
     *
     * @param receiver the stream
     * @param mapper   the operator given to each element
     * @return the mapped stream
     * @since 1.14.2
     */
    public static DoubleStream doubleStreamMap(DoubleStream receiver, DoubleUnaryOperator mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.map(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.map(value -> slot.element(() -> mapper.applyAsDouble(value))), slot);
    }

    /**
     * Weaves {@code DoubleStream.filter}, as {@link #intStreamFilter}.
     *
     * @param receiver  the stream
     * @param predicate what keeps an element
     * @return the filtered stream
     * @since 1.14.2
     */
    public static DoubleStream doubleStreamFilter(DoubleStream receiver, DoublePredicate predicate) {
        Objects.requireNonNull(predicate);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.filter(predicate);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.filter(value -> slot.element(() -> predicate.test(value))), slot);
    }

    /**
     * Weaves {@code DoubleStream.peek}, as {@link #intStreamPeek}.
     *
     * @param receiver the stream
     * @param action   what to run for each element as it passes
     * @return the peeked stream
     * @since 1.14.2
     */
    public static DoubleStream doubleStreamPeek(DoubleStream receiver, DoubleConsumer action) {
        Objects.requireNonNull(action);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.peek(action);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.peek(value -> slot.element(() -> {
            action.accept(value);
            return null;
        })), slot);
    }

    /**
     * Weaves {@code DoubleStream.mapToObj}, as {@link #intStreamMapToObj}; the stages behind it stay in the
     * pipeline the returned {@code Stream} ends.
     *
     * @param receiver the stream
     * @param mapper   the function given to each element
     * @return the mapped stream
     * @since 1.14.2
     */
    public static Stream<Object> doubleStreamMapToObj(DoubleStream receiver, DoubleFunction<Object> mapper) {
        Objects.requireNonNull(mapper);
        ControlledSchedule.point();
        if (AsyncTestContext.agentContext() == null) {
            return receiver.mapToObj(mapper);
        }
        StageSlot slot = new StageSlot();
        return staged(receiver, receiver.mapToObj(value -> slot.element(() -> mapper.apply(value))), slot);
    }

    /**
     * Weaves {@code DoubleStream.boxed}: it adds no lambda of its own, and carries the stages behind it to
     * the {@code Stream} it returns, so a woven {@code Stream} terminal operation still lends them
     * the run.
     *
     * @param receiver the stream
     * @return the elements as {@code Double}
     * @since 1.14.2
     */
    @SuppressWarnings("unchecked")
    public static Stream<Object> doubleStreamBoxed(DoubleStream receiver) {
        ControlledSchedule.point();
        Stream<Object> boxed = (Stream<Object>) (Stream<?>) receiver.boxed();
        return AsyncTestContext.agentContext() == null ? boxed : staged(receiver, boxed, null);
    }

    /**
     * Weaves {@code DoubleStream.forEachOrdered}, as {@link #intStreamForEachOrdered}.
     *
     * @param receiver the stream
     * @param action   what to run for each element, in encounter order
     * @since 1.14.2
     */
    public static void doubleStreamForEachOrdered(DoubleStream receiver, DoubleConsumer action) {
        Objects.requireNonNull(action);
        parallelTerminal(receiver, operation -> {
            receiver.forEachOrdered(operation == null ? action
                    : value -> operation.ordered(() -> action.accept(value)));
            return null;
        });
    }

    /**
     * Weaves {@code DoubleStream.reduce(double, DoubleBinaryOperator)}: the operator runs as a combine, since it
     * also merges partial results other subtasks built ({@link ParallelForEach#combined}).
     *
     * @param receiver the stream
     * @param identity the identity value
     * @param operator combines two values
     * @return the reduction
     * @since 1.14.2
     */
    public static double doubleStreamReduce(DoubleStream receiver, double identity, DoubleBinaryOperator operator) {
        Objects.requireNonNull(operator);
        return parallelTerminal(receiver, operation -> receiver.reduce(identity, doubleStreamCombined(operation, operator)));
    }

    /**
     * Weaves {@code DoubleStream.reduce(DoubleBinaryOperator)}, as the reduce with an identity.
     *
     * @param receiver the stream
     * @param operator combines two values
     * @return the reduction, if any element
     * @since 1.14.2
     */
    public static OptionalDouble doubleStreamReduce(DoubleStream receiver, DoubleBinaryOperator operator) {
        Objects.requireNonNull(operator);
        return parallelTerminal(receiver, operation -> receiver.reduce(doubleStreamCombined(operation, operator)));
    }

    private static DoubleBinaryOperator doubleStreamCombined(@Nullable ParallelForEach operation, DoubleBinaryOperator operator) {
        return operation == null ? operator
                : (left, right) -> inCombine(operation, () -> operator.applyAsDouble(left, right));
    }

    /**
     * Weaves {@code DoubleStream.collect}: supplier and accumulator run as elements, and the combiner,
     * which merges containers other subtasks filled, as a combine.
     *
     * @param receiver    the stream
     * @param supplier    makes a container
     * @param accumulator adds an element to one
     * @param combiner    merges two
     * @return the container
     * @since 1.14.2
     */
    public static Object doubleStreamCollect(DoubleStream receiver, Supplier<Object> supplier,
                                       ObjDoubleConsumer<Object> accumulator,
                                       BiConsumer<Object, Object> combiner) {
        Objects.requireNonNull(supplier);
        Objects.requireNonNull(accumulator);
        Objects.requireNonNull(combiner);
        return parallelTerminal(receiver, operation -> operation == null
                ? receiver.collect(supplier, accumulator, combiner)
                : receiver.collect(() -> inElement(operation, supplier),
                        (container, value) -> inElement(operation, () -> {
                            accumulator.accept(container, value);
                            return null;
                        }),
                        (left, right) -> inCombine(operation, () -> {
                            combiner.accept(left, right);
                            return null;
                        })));
    }

    /**
     * Weaves {@code DoubleStream.anyMatch}: the predicate runs as an element.
     *
     * @param receiver  the stream
     * @param predicate the test
     * @return whether any element passed
     * @since 1.14.2
     */
    public static boolean doubleStreamAnyMatch(DoubleStream receiver, DoublePredicate predicate) {
        Objects.requireNonNull(predicate);
        return parallelTerminal(receiver, operation -> receiver.anyMatch(operation == null ? predicate
                : value -> inElement(operation, () -> predicate.test(value))));
    }

    /**
     * Weaves {@code DoubleStream.allMatch}: the predicate runs as an element.
     *
     * @param receiver  the stream
     * @param predicate the test
     * @return whether every element passed
     * @since 1.14.2
     */
    public static boolean doubleStreamAllMatch(DoubleStream receiver, DoublePredicate predicate) {
        Objects.requireNonNull(predicate);
        return parallelTerminal(receiver, operation -> receiver.allMatch(operation == null ? predicate
                : value -> inElement(operation, () -> predicate.test(value))));
    }

    /**
     * Weaves {@code DoubleStream.noneMatch}: the predicate runs as an element.
     *
     * @param receiver  the stream
     * @param predicate the test
     * @return whether no element passed
     * @since 1.14.2
     */
    public static boolean doubleStreamNoneMatch(DoubleStream receiver, DoublePredicate predicate) {
        Objects.requireNonNull(predicate);
        return parallelTerminal(receiver, operation -> receiver.noneMatch(operation == null ? predicate
                : value -> inElement(operation, () -> predicate.test(value))));
    }

    /**
     * Weaves {@code DoubleStream.sum()}: the pipeline's woven stages run as its elements, and the caller is ordered after them once it returns.
     *
     * @param receiver the stream
     * @return the sum of the elements
     * @since 1.14.2
     */
    public static double doubleStreamSum(DoubleStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.sum());
    }

    /**
     * Weaves {@code DoubleStream.count()}, as {@link #doubleStreamSum}.
     *
     * @param receiver the stream
     * @return how many elements
     * @since 1.14.2
     */
    public static long doubleStreamCount(DoubleStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.count());
    }

    /**
     * Weaves {@code DoubleStream.average()}, as {@link #doubleStreamSum}.
     *
     * @param receiver the stream
     * @return the mean, if any element
     * @since 1.14.2
     */
    public static OptionalDouble doubleStreamAverage(DoubleStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.average());
    }

    /**
     * Weaves {@code DoubleStream.min()}, as {@link #doubleStreamSum}.
     *
     * @param receiver the stream
     * @return the least, if any element
     * @since 1.14.2
     */
    public static OptionalDouble doubleStreamMin(DoubleStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.min());
    }

    /**
     * Weaves {@code DoubleStream.max()}, as {@link #doubleStreamSum}.
     *
     * @param receiver the stream
     * @return the greatest, if any element
     * @since 1.14.2
     */
    public static OptionalDouble doubleStreamMax(DoubleStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.max());
    }

    /**
     * Weaves {@code DoubleStream.summaryStatistics()}, as {@link #doubleStreamSum}.
     *
     * @param receiver the stream
     * @return count, sum, least, greatest and mean
     * @since 1.14.2
     */
    public static DoubleSummaryStatistics doubleStreamSummaryStatistics(DoubleStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.summaryStatistics());
    }

    /**
     * Weaves {@code DoubleStream.toArray()}, as {@link #doubleStreamSum}.
     *
     * @param receiver the stream
     * @return the elements
     * @since 1.14.2
     */
    public static double[] doubleStreamToArray(DoubleStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.toArray());
    }

    /**
     * Weaves {@code DoubleStream.findFirst()}, as {@link #doubleStreamSum}.
     *
     * @param receiver the stream
     * @return the first element, if any
     * @since 1.14.2
     */
    public static OptionalDouble doubleStreamFindFirst(DoubleStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.findFirst());
    }

    /**
     * Weaves {@code DoubleStream.findAny()}, as {@link #doubleStreamSum}.
     *
     * @param receiver the stream
     * @return some element, if any
     * @since 1.14.2
     */
    public static OptionalDouble doubleStreamFindAny(DoubleStream receiver) {
        return parallelTerminal(receiver, operation -> receiver.findAny());
    }

    /**
     * Weaves {@code ExecutorService.shutdownNow()}: what comes back is the tasks {@link #execute}
     * was given, not the wrappers it queued (#1155), so code that re-queues or inspects them sees
     * its own. A list with no wrapper in it is returned as the executor made it.
     *
     * @param receiver the executor the call site invoked
     * @return the tasks that never started
     * @since 1.14.1
     */
    public static List<Runnable> shutdownNow(ExecutorService receiver) {
        ControlledSchedule.point();
        return unwrapped(receiver.shutdownNow());
    }

    /** {@return {@code queued} with each wrapper replaced by the task in it, which will not run now} */
    private static List<Runnable> unwrapped(List<Runnable> queued) {
        List<Runnable> unwrapped = null;
        for (int i = 0; i < queued.size(); i++) {
            if (queued.get(i) instanceof HandedTask handed && handed.task() instanceof Runnable task) {
                handed.abandoned();
                if (unwrapped == null) {
                    unwrapped = new ArrayList<>(queued);
                }
                unwrapped.set(i, task);
            }
        }
        return unwrapped == null ? queued : unwrapped;
    }

    /**
     * Weaves {@code ExecutorService.awaitTermination(long, TimeUnit)} (#1266): a {@code true}
     * return means every task the pool ran has ended, so the caller is ordered after what each
     * task a woven submit or execute wrapped did; each released into the pool as it ended. A
     * {@code false} return orders nothing. See {@link #poolTerminated} for which pools count.
     *
     * @param receiver the executor
     * @param timeout  how long to wait
     * @param unit     the unit of {@code timeout}
     * @return whether the executor terminated
     * @throws InterruptedException if interrupted while waiting
     * @since 1.14.3
     */
    public static boolean awaitTermination(ExecutorService receiver, long timeout, TimeUnit unit)
            throws InterruptedException {
        ControlledSchedule.point();
        awaited(receiver);
        boolean terminated = receiver.awaitTermination(timeout, unit);
        if (terminated) {
            poolTerminated(receiver);
        }
        return terminated;
    }

    /**
     * Weaves {@code ExecutorService.isTerminated()} (#2278): a {@code true} answer orders the caller
     * after the pool's tasks as {@link #awaitTermination} returning {@code true} does, a
     * {@code false} one orders nothing.
     *
     * @param receiver the executor asked
     * @return whether the executor terminated
     * @since 1.17.0
     */
    public static boolean isTerminated(ExecutorService receiver) {
        // A point: a loop polling this under a controlled schedule has to let the tasks run.
        ControlledSchedule.point();
        boolean terminated = receiver.isTerminated();
        if (terminated && ranWrappedTasks(receiver)) {
            HappensBefore.acquire(receiver);
        }
        return terminated;
    }

    /**
     * Weaves {@code ExecutorService.close()} (#1266), the end of a try-with-resources block over
     * an executor: it returns once every task has ended, so the caller is ordered after them as
     * after {@link #awaitTermination}. The common pool's {@code close} does nothing, which
     * {@link #poolTerminated} sees.
     *
     * @param receiver the executor
     * @since 1.14.3
     */
    public static void closeExecutor(ExecutorService receiver) {
        ControlledSchedule.point();
        AgentLockHooks.userOwnerClosing(receiver); // the close weaver never sees this call (#2250)
        awaited(receiver);
        receiver.close();
        poolTerminated(receiver);
    }

    /**
     * Tells the shutdown detector that the run waited for {@code pool} to end (#1271), so a pool
     * still running at analysis is reported as a wait that timed out, not as one nobody made. It
     * changes only that wording: the detector judges by the pool's own state, and ignores a pool
     * the run did not create.
     */
    private static void awaited(ExecutorService pool) {
        ExecutorShutdownDetector detector = AsyncTestContext.currentExecutorShutdownDetector();
        if (detector != null) {
            detector.recordAwaitTerminationCalled(pool);
        }
    }

    /**
     * The acquire half of a pool's termination: what every wrapped task released into
     * {@code pool} as it ended, when the pool reports itself terminated. Asked of the JDK's
     * executors and of a {@code ThreadPoolExecutor} subclass only, whose tasks are the only ones
     * wrapped, so no user executor is asked anything its caller did not ask. The common pool never
     * terminates, so its {@code close}, which waits for nothing, and its {@code awaitTermination},
     * which only waits for quiet, acquire nothing.
     */
    private static void poolTerminated(ExecutorService pool) {
        if (ranWrappedTasks(pool) && pool.isTerminated()) {
            HappensBefore.acquire(pool);
        }
    }

    /** {@return whether {@code pool} is of a kind whose tasks are wrapped, and release into it as they end} */
    private static boolean ranWrappedTasks(ExecutorService pool) {
        return pool instanceof ThreadPoolExecutor
                || pool.getClass().getName().startsWith("java.util.concurrent.");
    }

    /**
     * Weaves {@code ThreadPoolExecutor.remove(Runnable)}: the caller names the task it gave to
     * {@link #execute}, and the queue holds the wrapper around it (#1155).
     *
     * @param pool the pool the call site invoked
     * @param task the task to remove
     * @return whether it was removed
     * @since 1.14.1
     */
    public static boolean removeFromPool(ThreadPoolExecutor pool, Runnable task) {
        ControlledSchedule.point();
        int overrides = TASK_OVERRIDES.get(pool.getClass());
        HandedTask handed = overrides != SEES_WRAPPER && (overrides & OWN_REMOVE) != 0
                ? null : queuedAround(pool, task); // its own remove is handed the caller's task (#1238)
        if (handed == null) {
            return pool.remove(task);
        }
        boolean removed = pool.remove(handed);
        if (removed) {
            handed.abandoned();
        }
        return removed;
    }

    /** {@return the wrapper around {@code task} in {@code pool}'s queue, or {@code null}} */
    private static @Nullable HandedTask queuedAround(ThreadPoolExecutor pool, @Nullable Runnable task) {
        for (Runnable queued : pool.getQueue()) {
            if (queued instanceof HandedTask handed && Objects.equals(task, handed.task())) {
                return handed;
            }
        }
        return null;
    }

    /**
     * The pool a woven {@code execute} is calling, where code on the way may be handed the caller's own
     * task: an {@code execute} of the pool's own, for the super call it leads to (#1238), or a rejection
     * handler of the user's. Either may put that task into the pool's queue itself (#2229). One thread's,
     * for the length of that call.
     */
    private static final class PoolExecute {
        /** The receiver of the woven call; only a super call on this very pool wraps its task. */
        final ThreadPoolExecutor pool;
        /** The drain gate the task was scheduled for, or {@code null}. */
        final @Nullable Object gate;
        /** The task the woven call was given, or the one the last super call was. */
        Runnable task;
        /** The wrapper the pool is being handed now, which it refused if the task is queued meanwhile. */
        @Nullable HandedTask handed;

        PoolExecute(ThreadPoolExecutor pool, @Nullable Object gate, Runnable task) {
            this.pool = pool;
            this.gate = gate;
            this.task = task;
        }

        HandedTask wrapped() {
            return new HandedTask(task).endsIn(pool).drains(gate);
        }

        /** {@return a wrapper in the place of the one the pool refused}, which will never run */
        HandedTask wrappedAgain() {
            HandedTask again = wrapped();
            if (handed != null) {
                handed.abandoned();
                handed = null;
            }
            again.wasHandedOver(); // into the queue, so the calling thread does not run it before it returns
            return again;
        }
    }

    private static final ThreadLocal<@Nullable PoolExecute> POOL_EXECUTE = new ThreadLocal<>();

    /** {@return whether {@code pool} has an {@code execute} of its own, whose super call may wrap the task} */
    private static boolean wrapsAtItsSuperCall(ThreadPoolExecutor pool) {
        int overrides = TASK_OVERRIDES.get(pool.getClass());
        return overrides != SEES_WRAPPER && (overrides & OWN_EXECUTE) != 0 && queuesWrappers(pool);
    }

    /** {@return whether {@code pool} hands a refused task to a handler of the user's, not one of the JDK's} */
    private static boolean refusesToItsOwnHandler(ThreadPoolExecutor pool) {
        return !pool.getRejectedExecutionHandler().getClass().getName().startsWith("java.util.concurrent.");
    }

    private static void executeWhereAHandlerMayQueue(ThreadPoolExecutor pool, Runnable command, HandedTask handed) {
        PoolExecute outer = POOL_EXECUTE.get();
        PoolExecute now = new PoolExecute(pool, handed.drainGate, command);
        now.handed = handed;
        POOL_EXECUTE.set(now);
        try {
            pool.execute(handed);
        } finally {
            POOL_EXECUTE.set(outer);
        }
    }

    private static void executeThroughOverride(ThreadPoolExecutor pool, Runnable command, @Nullable Object gate) {
        PoolExecute outer = POOL_EXECUTE.get();
        POOL_EXECUTE.set(new PoolExecute(pool, gate, command));
        try {
            pool.execute(command);
        } finally {
            POOL_EXECUTE.set(outer);
        }
    }

    /**
     * Performs {@code super.execute(command)} for a {@code ThreadPoolExecutor} subclass the agent wove
     * (#1238), with {@code command} wrapped as {@link #execute} wraps it for a plain pool. The override
     * making the call was handed the caller's own task, so the wrapper starts only here, past the code
     * that could look at it. Not a schedule point: the {@link #execute} that led here was one.
     *
     * <p>Only a woven {@code execute} of this pool on this thread has its task wrapped. A task the JDK
     * hands over, as {@code submit} and an {@code ExecutorCompletionService} do, is passed on as it is:
     * wrapped, its accesses would belong to the run with nothing ordering them before the {@code get}
     * or {@code take} that waits for it, and correct code would be reported.
     *
     * @param pool     the pool, {@code this} in the override
     * @param command  what the override passes on
     * @param original the super method itself, taking the pool and the task
     * @throws Throwable what the super method throws, unchanged
     * @since 1.17.0
     */
    @SuppressWarnings("ReferenceEquality") // the pool, by identity
    public static void superExecute(ThreadPoolExecutor pool, Runnable command, MethodHandle original)
            throws Throwable {
        PoolExecute led = POOL_EXECUTE.get();
        if (led == null || led.pool != pool // NOPMD CompareObjectsWithEquals - this very pool
                || command == null || command instanceof ForkJoinTask
                // Already wrapped: a JDK handler hands the refused wrapper back to execute, as
                // DiscardOldestPolicy does, and wrapping it again hides the task (#2242 review).
                || command instanceof HandedTask) {
            original.invoke(pool, command);
            return;
        }
        led.task = command;
        HandedTask handed = led.wrapped();
        led.handed = handed;
        try {
            original.invoke(pool, (Runnable) handed);
            handed.wasHandedOver();
            led.handed = null;
        } catch (RuntimeException | Error refused) { // it never ran, or ran inline and threw, as in execute
            handed.abandoned();
            throw refused;
        }
    }

    /**
     * {@return a wrapper for {@code element}, where the calling thread is in a pool's own {@code execute}
     * or its rejection handler and puts the task it was given into that pool's queue itself; {@code null}
     * for any other element} An eager pool does so when its super call was refused, and a handler that
     * waits for room does, and without this the task ran as a thread of no run (#2229). The caller queues the wrapper in the element's place, and abandons it when the
     * queue does not take it.
     */
    @SuppressWarnings("ReferenceEquality") // the task and the queue, by identity
    static @Nullable HandedTask requeued(BlockingQueue<?> queue, @Nullable Object element) {
        PoolExecute led = POOL_EXECUTE.get();
        return led != null && element == led.task // NOPMD CompareObjectsWithEquals - this very task
                && led.pool.getQueue() == queue // NOPMD CompareObjectsWithEquals - and this very queue
                && !(element instanceof ForkJoinTask) ? led.wrappedAgain() : null;
    }

    /**
     * Performs {@code super.offer(element)} for a subclass of one of the JDK's queues the agent wove
     * (#2229): the task of a refused {@code execute} goes in wrapped, as it would have at the super call.
     * Every other element, and every other queue, is untouched. Not a schedule point.
     *
     * @param queue    the queue, {@code this} in the override
     * @param element  the element to add
     * @param original the super method itself, taking the queue and the element
     * @return whether the element was added
     * @throws Throwable what the super method throws, unchanged
     * @since 1.17.0
     */
    public static boolean superQueueOffer(BlockingQueue<?> queue, Object element, MethodHandle original)
            throws Throwable {
        HandedTask again = requeued(queue, element);
        if (again == null) {
            return (boolean) original.invoke(queue, element);
        }
        boolean added = false;
        try {
            added = (boolean) original.invoke(queue, (Object) again);
        } finally {
            if (!added) {
                again.abandoned();
            }
        }
        return added;
    }

    /**
     * Performs {@code super.offer(element, timeout, unit)}, as {@link #superQueueOffer(BlockingQueue,
     * Object, MethodHandle)} performs the untimed form. Dubbo's eager pool re-queues this way.
     *
     * @param queue    the queue, {@code this} in the override
     * @param element  the element to add
     * @param timeout  how long to wait for space
     * @param unit     the unit of {@code timeout}
     * @param original the super method itself, taking the queue and the arguments
     * @return whether the element was added
     * @throws Throwable what the super method throws, unchanged
     * @since 1.17.0
     */
    public static boolean superQueueOffer(BlockingQueue<?> queue, Object element, long timeout, TimeUnit unit,
                                          MethodHandle original) throws Throwable {
        HandedTask again = requeued(queue, element);
        if (again == null) {
            return (boolean) original.invoke(queue, element, timeout, unit);
        }
        boolean added = false;
        try {
            added = (boolean) original.invoke(queue, (Object) again, timeout, unit);
        } finally {
            if (!added) {
                again.abandoned();
            }
        }
        return added;
    }

    /**
     * Performs {@code super.put(element)}, as {@link #superQueueOffer(BlockingQueue, Object, MethodHandle)}
     * performs an offer.
     *
     * @param queue    the queue, {@code this} in the override
     * @param element  the element to add
     * @param original the super method itself, taking the queue and the element
     * @throws Throwable what the super method throws, unchanged
     * @since 1.17.0
     */
    public static void superQueuePut(BlockingQueue<?> queue, Object element, MethodHandle original)
            throws Throwable {
        HandedTask again = requeued(queue, element);
        if (again == null) {
            original.invoke(queue, element);
            return;
        }
        boolean added = false;
        try {
            original.invoke(queue, (Object) again);
            added = true;
        } finally {
            if (!added) {
                again.abandoned();
            }
        }
    }

    /**
     * {@return the pool's own queue where {@code read} is the view {@link #poolQueue} gave in its place,
     * or {@code read} itself} The agent inserts this before a cast or an {@code instanceof} to a queue
     * class in a method that reads a pool's queue: the view is of no such class, so without it a
     * correct {@code ((TaskQueue) pool.getQueue())} threw a {@code ClassCastException} inside a run.
     * Not a schedule point.
     *
     * @param read the object about to be cast or tested
     * @since 1.17.0
     */
    public static @Nullable Object queueBehindView(@Nullable Object read) {
        return read instanceof UnwrappingTaskQueue view ? view.queue() : read; // NOPMD LooseCoupling - this very view
    }

    /**
     * Performs {@code super.remove(task)} for a {@code ThreadPoolExecutor} subclass the agent wove
     * (#1238): the queue holds the wrapper around {@code task}, as in {@link #removeFromPool}.
     *
     * @param pool     the pool, {@code this} in the override
     * @param task     the task to remove
     * @param original the super method itself, taking the pool and the task
     * @return whether it was removed
     * @throws Throwable what the super method throws, unchanged
     * @since 1.17.0
     */
    public static boolean superRemove(ThreadPoolExecutor pool, Runnable task, MethodHandle original)
            throws Throwable {
        HandedTask handed = queuedAround(pool, task);
        if (handed == null) {
            return (boolean) original.invoke(pool, task);
        }
        boolean removed = (boolean) original.invoke(pool, (Runnable) handed);
        if (removed) {
            handed.abandoned();
        }
        return removed;
    }

    /**
     * Performs {@code super.shutdownNow()} for a {@code ThreadPoolExecutor} subclass the agent wove
     * (#1238), and gives the override the caller's own tasks, as {@link #shutdownNow} gives them to a
     * call from outside.
     *
     * @param pool     the pool, {@code this} in the override
     * @param original the super method itself, taking the pool
     * @return the tasks that never started
     * @throws Throwable what the super method throws, unchanged
     * @since 1.17.0
     */
    @SuppressWarnings("unchecked") // what ThreadPoolExecutor.shutdownNow returns
    public static List<Runnable> superShutdownNow(ThreadPoolExecutor pool, MethodHandle original)
            throws Throwable {
        return unwrapped((List<Runnable>) original.invoke(pool));
    }

    /**
     * Records that the agent rewrote every {@code super.execute}, {@code super.remove} and
     * {@code super.shutdownNow} in the pool class {@code className} to go through
     * {@link #superExecute}, {@link #superRemove} and {@link #superShutdownNow} (#1238), so overrides
     * of those methods there see the caller's tasks only. Called while the class is woven, before it
     * can be used; the tasks of a class with such an override that is never reported stay unwrapped.
     *
     * @param className the binary name of the rewritten class
     * @since 1.17.0
     */
    public static void poolSuperCallsWoven(String className) {
        if (className != null) {
            SUPER_CALLS_WOVEN.add(className);
        }
    }

    /**
     * Weaves {@code ThreadPoolExecutor.getQueue()} (#1173): where the pool queues wrappers around
     * the tasks {@link #execute} was given, woven code reads the queue through a view that holds
     * the caller's own tasks, removes them by those tasks, and tells the schedule a task taken out
     * of it will never run. Anywhere else the pool's own queue is returned, so its identity is
     * unchanged outside a run.
     *
     * @param pool the pool the call site invoked
     * @return the pool's queue, or a view of it that unwraps the tasks
     * @since 1.14.3
     */
    public static BlockingQueue<Runnable> poolQueue(ThreadPoolExecutor pool) {
        ControlledSchedule.point();
        BlockingQueue<Runnable> queue = pool.getQueue();
        return queuesWrappers(pool) || executesInvisibly(pool) ? new UnwrappingTaskQueue(queue) : queue;
    }

    /**
     * {@return the task the caller gave, where {@code task} is the wrapper {@link #execute} queued
     * around it, or {@code task} itself} The agent inserts this at the entry of a
     * {@code ThreadPoolExecutor} subclass's {@code beforeExecute} and {@code afterExecute}, and of a
     * {@code RejectedExecutionHandler}'s {@code rejectedExecution}, storing the result back into
     * the parameter, so the override is handed what the caller gave (#1173). Not a schedule point:
     * the pool, not the caller, calls these.
     *
     * @param task the task the pool handed the method
     * @since 1.14.3
     */
    public static Runnable poolTask(Runnable task) {
        return task instanceof HandedTask handed && handed.task() instanceof Runnable given ? given : task;
    }

    /**
     * Records that the agent rewrote {@code className}'s {@code beforeExecute},
     * {@code afterExecute} or {@code rejectedExecution} with {@link #poolTask} (#1173), so
     * {@link #execute} may wrap a task for a pool that overrides them or uses that handler. Called
     * by the agent while it weaves the class, before the class can be used; a class it never
     * reports keeps its pool's tasks unwrapped, the direction that cannot report correct code.
     *
     * @param className the binary name of the rewritten class
     * @since 1.14.3
     */
    public static void poolTaskOverrideWoven(String className) {
        if (className != null) {
            TASK_UNWRAPPING_CLASSES.add(className);
        }
    }

    /**
     * Records that {@code handler} is a lambda or method reference whose body the agent rewrote with
     * {@link #poolTask} (#1238), so {@link #execute} may wrap a task for a pool that uses it. The
     * agent inserts this right after the instruction that makes the handler, before anything can use
     * it. Its class is the runtime's own, one for each such instruction, so the class is what is kept.
     * Inserted, not substituted, and not a schedule point; runs inside user code, so it must not throw.
     *
     * @param handler the rejection handler just made
     * @since 1.17.0
     */
    public static void rejectionHandlerMade(Object handler) {
        if (handler != null && !TASK_UNWRAPPING_HANDLERS.contains(handler.getClass())) {
            TASK_UNWRAPPING_HANDLERS.add(handler.getClass());
        }
    }

    /**
     * Records a rejected submission with the run's {@code ThreadPoolMonitor} and hands the same
     * exception back to be rethrown unchanged (#1055). A rejection that propagates fails the test
     * anyway; one the calling code catches and drops loses the task silently, and this record is
     * the only trace of it. The pool is not registered: nothing here knows its bounds, and the
     * monitor skips its bound rules for a pool it only heard of through a rejection, where declaring
     * zeros would report "All 0 threads busy" (#501). The exception itself is handed over, so the
     * report grades the finding as the executor's own answer rather than the test's word (#1061).
     */
    private static RejectedExecutionException rejected(Object executor, RejectedExecutionException e) {
        ThreadPoolMonitor pools = AsyncTestContext.currentThreadPoolMonitor();
        if (pools != null) {
            pools.recordRejectedExecution(executor, e);
        }
        return e;
    }

    /** The task the calling thread is running, for a get to compare its pool with the future's. */
    static final ThreadLocal<@Nullable HandedTask> RUNNING_HANDED = new ThreadLocal<>();

    /**
     * {@return the counter of the drain gate the calling thread's pass runs for, or {@code null}}
     * (#2148): the one the {@link HandedTask} it runs was scheduled for by an execute, a
     * {@code Runnable} submit, an immediate schedule or a delayed re-arm. The gate, not the task object: a drain
     * that schedules {@code this::drain} makes a new object every time, and an existing gate hands back its counter
     * for any of them. The innermost wins: a handed task run inline inside a re-armed pass is the one running.
     */
    private static @Nullable Object runningPassGate() {
        HandedTask handed = RUNNING_HANDED.get();
        return handed != null ? handed.drainGate : null;
    }

    /**
     * {@return whether {@code scheduler} may run a {@link HandedTask} in place of the caller's task}
     * (#2148, #2290): the JDK's own {@code ScheduledThreadPoolExecutor}, by exact class, directly or behind
     * a wrapper an {@code Executors} factory built around one. It queues its own
     * {@code ScheduledFutureTask}s, so neither {@code getQueue()} nor {@code shutdownNow()} hands the
     * wrapper out, and {@code remove} of the caller's task never matched a queued entry anyway. A
     * subclass is left alone, directly or behind a wrapper, since its {@code decorateTask}, or an
     * override of the scheduling method, would be handed the wrapper, and so is every other one, the
     * {@code ForkJoinPool} that implements the interface since JDK 25 included.
     */
    private static boolean schedulesInvisibly(Executor scheduler) {
        Executor behind = behind(scheduler);
        return behind != null && behind.getClass() == ScheduledThreadPoolExecutor.class;
    }

    /** {@return the executor that the wrappers an {@code Executors} factory put around it forward to, or {@code null}
     * if it cannot be read} One that is not wrapped is its own answer. */
    private static @Nullable Executor behind(Executor executor) {
        @Nullable Executor behind = executor;
        // Nested wrappers resolve as executesInvisibly resolves them; the depth bounds a cycle.
        for (int depth = 0; depth < 8 && behind != null
                && behind.getClass().getName().startsWith("java.util.concurrent.Executors$"); depth++) {
            Executor unwrapped = UNCONFIGURABLE.get(behind);
            behind = unwrapped != null ? unwrapped : delegate(behind);
        }
        return behind;
    }

    /** {@return {@code task} as {@code scheduler} is to run it, or {@code null} when it is to run the task itself} */
    private static @Nullable HandedTask scheduled(ScheduledExecutorService scheduler, @Nullable Object task) {
        // It ends in this pool, and is not said to run on it: a queue of delayed tasks is no queue of waiting ones.
        return task == null || !schedulesInvisibly(scheduler) ? null : HandedTask.outsideTheRound(task).endsIn(scheduler);
    }

    /** As {@link #scheduled}, for a task that {@code scheduler} is to run over and over. */
    private static @Nullable RepeatedTask repeated(ScheduledExecutorService scheduler, @Nullable Runnable task) {
        return task == null || !schedulesInvisibly(scheduler) ? null : new RepeatedTask(task, scheduler);
    }

    /**
     * {@return the gate a hand-off of {@code task} that opened none carries on, or {@code null}}
     * (#2148): the one the running pass re-arms with it, or the one the thread just took from, so a
     * drain re-triggered while its counter is above 0, or handed on through a timer, keeps its gate.
     * Three thread-local reads and up to three scans of the gates (at most 64), no allocation, made
     * only while a gate is open; a dead gate is pruned only when another opens, so this holds from
     * the first gate on.
     */
    private static @Nullable Object carried(@Nullable Runnable task) {
        if (task == null || !MissedSignalDetector.agentHasGates()) {
            return null;
        }
        return MissedSignalDetector.agentReArmedGate(runningPassGate(), task);
    }

    /**
     * Tells {@code EXECUTOR_DEADLOCK} when a task is about to block on a task of its own pool
     * (#1160), and {@return that pool, for {@link #siblingWaitEnds}, or {@code null}} when this get
     * is anything else. A {@code ForkJoinPool} is left out: a waiting worker runs other tasks.
     */
    @SuppressWarnings("ReferenceEquality") // the same pool, by identity
    private static @Nullable Object siblingWaitBegins(Future<?> future) {
        HandedTask running = RUNNING_HANDED.get();
        if (running == null || running.runsOn == null || FinishedFutures.isDone(future)
                || !(Submissions.peek(future) instanceof HandedTask nested)
                || nested.executor != running.runsOn) { // NOPMD CompareObjectsWithEquals - identity
            return null;
        }
        return recordSiblingWait(running.runsOn, () -> 1);
    }

    /**
     * Records that a task of {@code pool} now waits on tasks of it, and {@return {@code pool}, or
     * {@code null} when it has no bound this can read}.
     *
     * @param pool  the pool the caller is running on
     * @param tasks how many tasks it waits for, asked only where the answer is needed: it may be a collection's own
     */
    private static @Nullable Object recordSiblingWait(Object pool, IntSupplier tasks) {
        ExecutorDeadlockDetector detector = AsyncTestContext.currentExecutorDeadlockDetector();
        if (detector == null) {
            return null;
        }
        if (pool instanceof ThreadPoolExecutor bounded) {
            // A pool only grows past its core once the queue refuses a task.
            int threads = bounded.getQueue().remainingCapacity() > 0
                    ? bounded.getCorePoolSize() : bounded.getMaximumPoolSize();
            detector.agentSiblingWait(pool, threads, Math.max(bounded.getQueue().size(), tasks.getAsInt()));
            return pool;
        }
        if (SINGLE_THREAD_WRAPPERS.contains(pool.getClass().getName())) {
            // The only thread is this one, so a task it waits for, which is not done, is queued.
            detector.agentSiblingWait(pool, 1, 1);
            return pool;
        }
        return null;
    }

    /**
     * {@return how many tasks {@code tasks} holds, or 0 for {@code null}}, which is the pool's to
     * refuse with its own exception once the call is handed on (#1415). The collection answers for itself, so it is
     * asked only where the answer is needed: the executor asks it too.
     */
    private static int taskCount(@Nullable Collection<?> tasks) {
        return tasks == null ? 0 : tasks.size();
    }

    /**
     * {@return whether {@code receiver}'s timed {@code invokeAll} is {@code AbstractExecutorService}'s
     * own}, which checks the timeout before it hands over the first task, so a timeout already
     * elapsed hands over none (#2105 review), and {@code newSingleThreadExecutor()}'s wrapper, which
     * delegates to such a pool. {@code ForkJoinPool} and the virtual-thread executor submit every
     * task first; another delegating wrapper counts as handing them over. Read only for such a timeout, a rare call; an answer it cannot get is
     * no, so the tasks count as handed over.
     */
    private static boolean handsOverNothingOnceElapsed(ExecutorService receiver) {
        if (SINGLE_THREAD_WRAPPERS.contains(receiver.getClass().getName())) {
            return true; // newSingleThreadExecutor() delegates to a ThreadPoolExecutor, which inherits the loop
        }
        try {
            return java.util.concurrent.AbstractExecutorService.class.equals(receiver.getClass()
                    .getMethod("invokeAll", Collection.class, long.class, TimeUnit.class).getDeclaringClass());
        } catch (NoSuchMethodException | RuntimeException | LinkageError e) {
            return false; // a public signature naming a class absent at run time: the call must not fail here
        }
    }

    /** {@return what {@link #recordSiblingWait} does when the task this thread runs is one of {@code pool}'s, else {@code null}} */
    @SuppressWarnings("ReferenceEquality") // the same pool, by identity
    private static @Nullable Object batchWaitBegins(ExecutorService pool, IntSupplier tasks) {
        HandedTask running = RUNNING_HANDED.get();
        return running != null && running.runsOn == pool // NOPMD CompareObjectsWithEquals - identity
                ? recordSiblingWait(pool, tasks) : null;
    }

    /**
     * Weaves {@code ExecutorService.invokeAll(Collection)}. A task of this pool that calls it waits
     * for tasks of its own pool, as a {@code get} on one does (#1175). On a pool that may drop a task
     * in silence the call is followed while it waits, since it then never returns (#2240). On a JDK executor each
     * task runs as a {@link HandedTask}, and the caller comes after every one that was not cancelled (#2290).
     *
     * @param receiver the executor
     * @param tasks    the tasks to run and wait for
     * @return their futures
     * @throws InterruptedException if interrupted while waiting
     * @since 1.14.1
     */
    public static List<Future<Object>> invokeAll(ExecutorService receiver,
                                                 Collection<? extends Callable<Object>> tasks)
            throws InterruptedException {
        ControlledSchedule.point();
        DiscardedTaskFutureDetector discarded = AsyncTestContext.currentDiscardedTaskFutureDetector();
        HandedBatch batch = HandedBatch.of(receiver, tasks);
        int count = batch == null ? taskCount(tasks) : 0; // read before the call, which the tasks may change
        Object pool = batchWaitBegins(receiver, batch == null ? () -> count : tasks::size); // may throw, the tasks' own
        Collection<? extends Callable<Object>> given = batch == null ? tasks : batch.tasks();
        var followed = discarded == null ? null : discarded.invokeAllStarts(threadPool(receiver), given);
        MissedSignalDetector.agentScheduleCalling(); // a Callable is no drain (#2105)
        boolean accepted = false;
        try {
            var result = receiver.invokeAll(followed == null ? given : followed.tasks());
            // No tasks accepted none, left for a fallback execute; decided from the tasks, not from
            // the result, which an executor may return as null (#2105 review).
            accepted = (batch == null ? count : batch.read()) > 0;
            if (batch != null) {
                batch.allDone(result);
            }
            return result;
        } catch (InterruptedException e) {
            // Thrown once the tasks were accepted (some may have been cancelled unrun): answered.
            accepted = true;
            throw e;
        } finally {
            if (discarded != null && followed != null) {
                discarded.invokeAllEnded(followed);
            }
            // Anything else (a rejection, no tasks, a null task) leaves the add for a fallback execute.
            if (accepted) {
                MissedSignalDetector.agentScheduleAnswered();
            } else {
                MissedSignalDetector.agentScheduleThrew();
            }
            siblingWaitEnds(pool);
        }
    }

    /**
     * Weaves {@code ExecutorService.invokeAny(Collection)}, as
     * {@link #invokeAll(ExecutorService, Collection)}. The caller comes after the task whose value it got, not
     * after one still running.
     *
     * @param receiver the executor
     * @param tasks    the tasks to run, one of which must finish
     * @return the result of one that did
     * @throws InterruptedException if interrupted while waiting
     * @throws ExecutionException   if none finished normally
     * @since 1.14.1
     */
    public static @Nullable Object invokeAny(ExecutorService receiver,
                                             Collection<? extends Callable<Object>> tasks)
            throws InterruptedException, ExecutionException {
        ControlledSchedule.point();
        HandedBatch batch = HandedBatch.of(receiver, tasks);
        Object pool = batchWaitBegins(receiver, () -> taskCount(tasks));
        MissedSignalDetector.agentScheduleCalling(); // a Callable is no drain (#2105)
        boolean accepted = false;
        try {
            var result = receiver.invokeAny(batch == null ? tasks : batch.tasks());
            accepted = true;
            if (batch != null) {
                batch.anyReturned(result);
            }
            return result;
        } catch (InterruptedException | ExecutionException e) {
            // Thrown once the tasks were accepted (some may have been cancelled unrun): answered.
            accepted = true;
            if (batch != null && e instanceof ExecutionException) {
                batch.allFailed();
            }
            throw e;
        } finally {
            // Anything else (a rejection, no tasks, a null task) leaves the add for a fallback execute.
            if (accepted) {
                MissedSignalDetector.agentScheduleAnswered();
            } else {
                MissedSignalDetector.agentScheduleThrew();
            }
            siblingWaitEnds(pool);
        }
    }

    /**
     * Weaves {@code ExecutorService.invokeAny(Collection, long, TimeUnit)}, as
     * {@link #invokeAll(ExecutorService, Collection)}.
     *
     * @param receiver the executor
     * @param tasks    the tasks to run, one of which must finish
     * @param timeout  how long to wait
     * @param unit     the unit of {@code timeout}
     * @return the result of one that did
     * @throws InterruptedException if interrupted while waiting
     * @throws ExecutionException   if none finished normally
     * @throws TimeoutException     if the wait timed out
     * @since 1.14.1
     */
    public static @Nullable Object invokeAny(ExecutorService receiver,
                                             Collection<? extends Callable<Object>> tasks,
                                             long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
        ControlledSchedule.point();
        HandedBatch batch = HandedBatch.of(receiver, tasks);
        Object pool = batchWaitBegins(receiver, () -> taskCount(tasks));
        MissedSignalDetector.agentScheduleCalling(); // a Callable is no drain (#2105)
        boolean accepted = false;
        try {
            var result = receiver.invokeAny(batch == null ? tasks : batch.tasks(), timeout, unit);
            accepted = true;
            if (batch != null) {
                batch.anyReturned(result);
            }
            return result;
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            // Thrown once the tasks were accepted (some may have been cancelled unrun): answered.
            accepted = true;
            if (batch != null && e instanceof ExecutionException) {
                batch.allFailed();
            }
            throw e;
        } finally {
            // Anything else (a rejection, no tasks, a null task) leaves the add for a fallback execute.
            if (accepted) {
                MissedSignalDetector.agentScheduleAnswered();
            } else {
                MissedSignalDetector.agentScheduleThrew();
            }
            siblingWaitEnds(pool);
        }
    }

    /**
     * Weaves {@code ExecutorService.invokeAll(Collection, long, TimeUnit)}, as
     * {@link #invokeAll(ExecutorService, Collection)}.
     *
     * @param receiver the executor
     * @param tasks    the tasks to run and wait for
     * @param timeout  how long to wait
     * @param unit     the unit of {@code timeout}
     * @return their futures
     * @throws InterruptedException if interrupted while waiting
     * @since 1.14.1
     */
    public static List<Future<Object>> invokeAll(ExecutorService receiver,
                                                 Collection<? extends Callable<Object>> tasks,
                                                 long timeout, TimeUnit unit)
            throws InterruptedException {
        ControlledSchedule.point();
        HandedBatch batch = HandedBatch.of(receiver, tasks);
        int count = batch == null ? taskCount(tasks) : 0; // read before the call, which the tasks may change
        Object pool = batchWaitBegins(receiver, batch == null ? () -> count : tasks::size);
        MissedSignalDetector.agentScheduleCalling(); // a Callable is no drain (#2105)
        boolean accepted = false;
        try {
            var result = receiver.invokeAll(batch == null ? tasks : batch.tasks(), timeout, unit);
            if (batch != null) {
                batch.allDone(result);
            }
            // No tasks accepted none; nor did a timeout already elapsed on AbstractExecutorService's
            // own invokeAll, which returns every task cancelled before handing one over. Both are left
            // for a fallback execute (#2105 review). The timeout's sign is read, not the unit, which
            // the call may have accepted as null.
            accepted = (batch == null ? count : batch.read()) > 0
                    && (timeout > 0 || !handsOverNothingOnceElapsed(receiver));
            return result;
        } catch (InterruptedException e) {
            // Thrown once the tasks were accepted (some may have been cancelled unrun): answered.
            accepted = true;
            throw e;
        } finally {
            // Anything else (a rejection, no tasks, a null task) leaves the add for a fallback execute.
            if (accepted) {
                MissedSignalDetector.agentScheduleAnswered();
            } else {
                MissedSignalDetector.agentScheduleThrew();
            }
            siblingWaitEnds(pool);
        }
    }

    // ---- CompletionService (#2290) -----------------------------------------------------------

    /**
     * Weaves {@code CompletionService.submit(Callable)}: on the JDK's own {@code ExecutorCompletionService} the
     * task runs as a {@link HandedTask}, as one handed to {@link #submit(ExecutorService, Callable)} does, and
     * whoever takes its future comes after it. On any other the task is submitted unchanged.
     *
     * @param receiver the completion service
     * @param task     the work submitted
     * @return the task's future
     * @since 1.17.0
     */
    public static Future<Object> completionSubmit(CompletionService<Object> receiver, Callable<Object> task) {
        ControlledSchedule.point();
        HandedTask handed = collected(receiver, task);
        MissedSignalDetector.agentScheduleCalling(); // a Callable is no drain (#2105)
        try {
            return answered(handed == null ? receiver.submit(task)
                    : Submissions.rememberWeakly(receiver.submit((Callable<Object>) handed), handed));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionService.submit(Runnable, Object)}, as
     * {@link #completionSubmit(CompletionService, Callable)}.
     *
     * @param receiver the completion service
     * @param task     the work submitted
     * @param result   what its future returns once it ran
     * @return the task's future
     * @since 1.17.0
     */
    public static Future<Object> completionSubmit(CompletionService<Object> receiver, Runnable task,
                                                  @Nullable Object result) {
        ControlledSchedule.point();
        HandedTask handed = collected(receiver, task);
        MissedSignalDetector.agentScheduleCalling();
        try {
            return answered(handed == null ? receiver.submit(task, result)
                    : Submissions.rememberWeakly(receiver.submit((Runnable) handed, result), handed));
        } catch (RuntimeException | Error e) {
            MissedSignalDetector.agentScheduleThrew();
            throw e;
        }
    }

    /**
     * Weaves {@code CompletionService.take()}: the caller comes after the task whose future it took, before it asks
     * for its value.
     *
     * @param receiver the completion service
     * @return the future of a task that completed
     * @throws InterruptedException if interrupted while waiting
     * @since 1.17.0
     */
    public static Future<Object> completionTake(CompletionService<Object> receiver) throws InterruptedException {
        ControlledSchedule.point();
        Future<Object> taken = receiver.take();
        collectedOne(receiver, taken);
        return taken;
    }

    /**
     * Weaves {@code CompletionService.poll()}, as {@link #completionTake}; one that found nothing orders nothing.
     *
     * @param receiver the completion service
     * @return the future of a task that completed, or {@code null}
     * @since 1.17.0
     */
    public static @Nullable Future<Object> completionPoll(CompletionService<Object> receiver) {
        ControlledSchedule.point();
        Future<Object> taken = receiver.poll();
        collectedOne(receiver, taken);
        return taken;
    }

    /**
     * Weaves {@code CompletionService.poll(long, TimeUnit)}, as {@link #completionPoll(CompletionService)}.
     *
     * @param receiver the completion service
     * @param timeout  how long to wait
     * @param unit     the unit of {@code timeout}
     * @return the future of a task that completed, or {@code null}
     * @throws InterruptedException if interrupted while waiting
     * @since 1.17.0
     */
    public static @Nullable Future<Object> completionPoll(CompletionService<Object> receiver, long timeout,
                                                          TimeUnit unit) throws InterruptedException {
        ControlledSchedule.point();
        Future<Object> taken = receiver.poll(timeout, unit);
        collectedOne(receiver, taken);
        return taken;
    }

    /**
     * {@return {@code task} as {@code service} is to run it, or {@code null} when it is to run the task itself} The
     * service asks an executor that extends {@code AbstractExecutorService} to make the future, and one of the
     * user's may look at the task to do so.
     */
    private static @Nullable HandedTask collected(CompletionService<Object> service, @Nullable Object task) {
        if (task == null || service.getClass() != ExecutorCompletionService.class) {
            return null;
        }
        Object executor = COMPLETION_EXECUTOR.of(service);
        if (executor == null || (executor instanceof AbstractExecutorService pool && !runsInvisibly(pool))) {
            return null;
        }
        return HandedTask.outsideTheRound(task).onExecutor(executor).once().collectedBy(service); // it makes its own future
    }

    /** Orders the calling thread, which got {@code taken} from {@code service}, after the work behind it. */
    private static void collectedOne(CompletionService<Object> service, @Nullable Future<Object> taken) {
        if (taken == null || !FinishedFutures.isKnownDone(taken)) {
            return;
        }
        if (FinishedFutures.isKnown(taken) || FinishedFutures.isCancelled(taken)) {
            observed(taken, Submissions.peek(taken));
        } else {
            // Taken before the submit that made it has returned, or not known any more, with more futures around than are
            // remembered: after every task that ended by now, this one among them.
            HappensBefore.acquire(service);
        }
    }

    /** What {@code Executors.newSingleThreadExecutor()} returns, on the JDKs this library supports. */
    private static final Set<String> SINGLE_THREAD_WRAPPERS = Set.of(
            "java.util.concurrent.Executors$AutoShutdownDelegatedExecutorService",
            "java.util.concurrent.Executors$FinalizableDelegatedExecutorService");

    /** Ends the wait {@link #siblingWaitBegins} recorded, if it recorded one. */
    private static void siblingWaitEnds(@Nullable Object pool) {
        if (pool == null) {
            return;
        }
        ExecutorDeadlockDetector detector = AsyncTestContext.currentExecutorDeadlockDetector();
        if (detector != null) {
            detector.recordSiblingWaitEnded(pool);
        }
    }

    /**
     * {@return the controlled schedule's adoption of the task behind {@code future}, or
     * {@code null}}: what a wait for its result hands the schedule, so the wait happens inside it
     * (#1049). Only a future this thread got from a woven submission is known.
     */
    private static @Nullable Object adoptionBehind(Object future) {
        return Submissions.peek(future) instanceof HandedTask handed ? handed.adoption : null;
    }

    /**
     * The scheduling point before a woven wait for {@code future}'s result. A future that is done
     * already cannot block, so it is a plain point: waiting for the adopted task behind it, which
     * may never run when the future was cancelled while queued or completed by hand, lasted the
     * stall bound and counted an escape that ended the seed's replay (#1514).
     */
    private static void awaitingResult(Future<?> future) {
        if (FinishedFutures.isDone(future)) {
            // A task not started by now never will be: the executor skips the task of a done
            // future. Its slot is done, or the plain point hands the round to it and waits.
            if (Submissions.peek(future) instanceof HandedTask handed) {
                handed.abandoned();
            }
            ControlledSchedule.point();
        } else {
            ControlledSchedule.awaitingTask(adoptionBehind(future));
        }
    }

    /** In {@link #TASK_OVERRIDES}: an override of this pool may be handed or hand out the wrapper. */
    private static final int SEES_WRAPPER = -1;
    /** In {@link #TASK_OVERRIDES}: the pool has an {@code execute} of its own, whose super call wraps. */
    private static final int OWN_EXECUTE = 1;
    /** In {@link #TASK_OVERRIDES}: the pool has a {@code remove} of its own, whose super call finds the wrapper. */
    private static final int OWN_REMOVE = 2;

    /**
     * A method of a {@code ThreadPoolExecutor} that is handed a task the pool was given, or a list of
     * them: an override would see the wrapper {@link #execute} queues (#1173).
     *
     * @param entered whether the agent unwraps the task at the override's entry, rather than at its
     *                super call
     * @param bit     what {@link #TASK_OVERRIDES} notes for an override whose super call the agent wove
     */
    private record TaskMethod(String name, List<Class<?>> takes, boolean entered, int bit) {

        boolean isDeclaredBy(java.lang.reflect.Method declared) {
            return declared.getName().equals(name) && List.of(declared.getParameterTypes()).equals(takes);
        }
    }

    private static final List<TaskMethod> TASK_METHODS = List.of(
            new TaskMethod("execute", List.of(Runnable.class), false, OWN_EXECUTE),
            new TaskMethod("beforeExecute", List.of(Thread.class, Runnable.class), true, 0),
            new TaskMethod("afterExecute", List.of(Runnable.class, Throwable.class), true, 0),
            new TaskMethod("remove", List.of(Runnable.class), false, OWN_REMOVE),
            new TaskMethod("shutdownNow", List.of(), false, 0));

    /** Names of the pools whose super calls the agent rewrote ({@link #poolSuperCallsWoven}, #1238). */
    private static final Set<String> SUPER_CALLS_WOVEN = ConcurrentHashMap.newKeySet();

    /**
     * Names of the classes whose {@code beforeExecute}, {@code afterExecute} or
     * {@code rejectedExecution} the agent rewrote to hand over the caller's task (#1173).
     */
    private static final Set<String> TASK_UNWRAPPING_CLASSES = ConcurrentHashMap.newKeySet();

    /**
     * Classes of the lambda and method reference handlers whose body the agent rewrote the same way
     * (#1238). By class, not name: the runtime may reuse a hidden class's name once it is unloaded.
     */
    private static final Set<Class<?>> TASK_UNWRAPPING_HANDLERS =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    /**
     * Per {@code ThreadPoolExecutor} class: {@link #SEES_WRAPPER} when a class between it and the pool
     * declares one of {@link #TASK_METHODS} that would be handed the wrapper, else which of the
     * others it overrides. A {@code beforeExecute} or {@code afterExecute} in a class the agent
     * rewrote is handed the caller's task (#1173), and so is an {@code execute}, {@code remove} or
     * {@code shutdownNow} whose super calls it rewrote (#1238). A class reflection cannot read counts
     * as seeing the wrapper, as does a {@code ScheduledThreadPoolExecutor} subclass.
     */
    private static final ClassValue<Integer> TASK_OVERRIDES = new ClassValue<>() {
        @Override
        protected Integer computeValue(Class<?> type) {
            int overrides = 0;
            try {
                for (Class<?> c = type; c != ThreadPoolExecutor.class; c = c.getSuperclass()) {
                    for (java.lang.reflect.Method declared : c.getDeclaredMethods()) {
                        for (TaskMethod method : TASK_METHODS) {
                            if (!method.isDeclaredBy(declared)) {
                                continue;
                            }
                            if (!(method.entered() ? TASK_UNWRAPPING_CLASSES : SUPER_CALLS_WOVEN).contains(c.getName())) {
                                return SEES_WRAPPER;
                            }
                            overrides |= method.bit();
                        }
                    }
                }
                return overrides;
            } catch (RuntimeException | LinkageError unreadable) { // NOPMD - unreadable means "may override"
                return SEES_WRAPPER;
            }
        }
    };

    /**
     * The JDK's own rejection policies, by exact class. They run, drop or name a rejected task and
     * never look at what it is; a handler of the caller's own may, so its pool is not wrapped for
     * (#1173).
     */
    private static final Set<Class<?>> JDK_REJECTION_POLICIES = Set.of(
            ThreadPoolExecutor.AbortPolicy.class, ThreadPoolExecutor.CallerRunsPolicy.class,
            ThreadPoolExecutor.DiscardPolicy.class, ThreadPoolExecutor.DiscardOldestPolicy.class);

    /**
     * Per rejection handler class: whether it is one of the JDK's policies, or its
     * {@code rejectedExecution} is declared in a class the agent rewrote to hand over the caller's
     * task (#1173), or it is a lambda or method reference the agent rewrote the body of (#1238). A
     * class reflection cannot read counts as looking at the task.
     */
    private static final ClassValue<Boolean> HANDLER_SEES_NO_WRAPPER = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            if (JDK_REJECTION_POLICIES.contains(type) || TASK_UNWRAPPING_HANDLERS.contains(type)) {
                return true;
            }
            try {
                return TASK_UNWRAPPING_CLASSES.contains(type.getMethod("rejectedExecution",
                        Runnable.class, ThreadPoolExecutor.class).getDeclaringClass().getName());
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unreadable) { // NOPMD - unreadable means "may look"
                return false;
            }
        }
    };

    /**
     * {@return whether {@code execute} wraps its task for {@code executor}}
     *
     * <p>A {@code ThreadPoolExecutor} qualifies inside a run (#1155), as does a subclass that
     * overrides none of the methods a task reaches (#1173): a {@code beforeExecute},
     * {@code afterExecute}, {@code execute}, {@code remove} or {@code shutdownNow} of its own would
     * be handed the wrapper. A {@code beforeExecute} or {@code afterExecute} the agent rewrote is
     * handed the caller's task instead ({@link #poolTask}), so it does not count. A pool with a
     * rewritten {@code execute} of its own is handed the caller's task here, and wraps it at its super
     * call ({@link #superExecute}, #1238). See {@link #queuesWrappers} for what else a pool needs;
     * outside a run nothing is wrapped.
     *
     * <p>An {@code Executors.unconfigurable*} wrapper hands back only what the executor behind it
     * hands back, so it is judged by that executor, when a woven call made it (#1107). A wrapper a
     * factory builds inside the JDK, such as the one {@code Executors.newSingleThreadExecutor()}
     * returns, is judged the same way by the executor its {@code e} field holds, where
     * {@code java.util.concurrent} is open to this library (#1269). Both are consulted only for
     * the JDK's own wrapper classes, so no other execute pays for the lookup.
     */
    private static boolean executesInvisibly(Executor executor) {
        Class<?> type = executor.getClass();
        if (type == ForkJoinPool.class || type == ScheduledThreadPoolExecutor.class
                || "java.util.concurrent.ThreadPerTaskExecutor".equals(type.getName())) {
            return true;
        }
        if (executor instanceof ThreadPoolExecutor pool) {
            return (TASK_OVERRIDES.get(type) & OWN_EXECUTE) == 0 && queuesWrappers(pool);
        }
        if (!type.getName().startsWith("java.util.concurrent.Executors$")) {
            return false;
        }
        Executor behind = UNCONFIGURABLE.get(executor);
        if (behind == null) {
            behind = delegate(executor);
        }
        return behind != null && executesInvisibly(behind);
    }

    /**
     * {@return whether {@code pool}, inside a run, may hold a wrapper in place of a caller's task} No
     * override of its own may see one, nor its rejection handler: that is one of the JDK's policies, or
     * one whose {@code rejectedExecution} the agent rewrote. Nor may its queue: a
     * {@code PriorityBlockingQueue} casts its elements to {@code Comparable} or hands them to the
     * caller's comparator, so the wrapper made a correct {@code execute} throw (#2227). Only the
     * JDK's first-in-first-out queues and their subclasses are known not to look.
     * {@link #shutdownNow}, {@link #removeFromPool} and {@link #poolQueue} keep the wrapper from showing
     * to woven code.
     */
    private static boolean queuesWrappers(ThreadPoolExecutor pool) {
        if (TASK_OVERRIDES.get(pool.getClass()) == SEES_WRAPPER || AsyncTestContext.agentContext() == null
                || !HANDLER_SEES_NO_WRAPPER.get(pool.getRejectedExecutionHandler().getClass())) {
            return false;
        }
        BlockingQueue<Runnable> queue = pool.getQueue();
        return queue instanceof LinkedBlockingQueue || queue instanceof SynchronousQueue
                || queue instanceof ArrayBlockingQueue || queue instanceof LinkedTransferQueue
                || queue instanceof LinkedBlockingDeque;
    }

    /**
     * {@code Executors$DelegatedExecutorService}'s private {@code e} field, the executor every
     * wrapper an {@code Executors} factory builds forwards to (#1269).
     */
    private static final JdkField DELEGATE =
            new JdkField("java.util.concurrent.Executors$DelegatedExecutorService", "e", ExecutorService.class);

    /** {@code ExecutorCompletionService}'s private {@code executor} field, where it hands its tasks (#2290). */
    private static final JdkField COMPLETION_EXECUTOR =
            new JdkField("java.util.concurrent.ExecutorCompletionService", "executor", Executor.class);

    /**
     * A private field of a class of the JDK's, which needs {@code java.util.concurrent} open to this library. The
     * agent opens it under collection weaving, the mode that weaves {@code execute} (#1269).
     */
    private static final class JdkField {
        private final String owner;
        private final String name;
        private final Class<?> type;

        /** The field, or {@code null} until it has been opened for reading. */
        private volatile @Nullable Field opened;

        JdkField(String owner, String name, Class<?> type) {
            this.owner = owner;
            this.name = name;
            this.type = type;
        }

        /** {@return what the field of {@code holder} holds, or {@code null} if it cannot be read} */
        @Nullable Object of(Object holder) {
            Field field = opened;
            try {
                if (field == null) {
                    field = Class.forName(owner).getDeclaredField(name);
                    if (!type.isAssignableFrom(field.getType()) || !field.trySetAccessible()) {
                        return null;
                    }
                    opened = field;
                }
                return field.getDeclaringClass().isInstance(holder) ? field.get(holder) : null;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) { // NOPMD - a closed package or another JDK's layout leaves the executor unjudged
                return null;
            }
        }
    }

    /** {@return the executor {@code wrapper} forwards to, or {@code null} if it cannot be read} */
    private static @Nullable Executor delegate(Executor wrapper) {
        return (Executor) DELEGATE.of(wrapper);
    }

    /**
     * {@return whether wrapping {@code task} for {@code executor} changes nothing it can observe}
     *
     * <p>{@link Class#getName()} is cached, so this allocates nothing.
     */
    private static boolean wrapsInvisibly(ExecutorService executor, @Nullable Object task) {
        return task != null && !(task instanceof ForkJoinTask) && runsInvisibly(executor);
    }

    /**
     * {@return whether {@code executor} is one of the JDK's, which hands the tasks it is given to nobody} Behind an
     * {@code Executors} wrapper may be one of the user's, whose {@code newTaskFor} looks at what it is given.
     */
    static boolean runsInvisibly(ExecutorService executor) {
        Executor behind = behind(executor);
        return behind == null || behind.getClass().getName().startsWith("java.util.concurrent.");
    }

    /**
     * {@return whether {@code executor} is a wrapper that cannot be looked into} Behind it may be a pool of the
     * user's that runs a task again, one that failed say.
     */
    static boolean isOpaque(Object executor) {
        return executor instanceof Executor wrapper && behind(wrapper) == null
                && !SINGLE_THREAD_WRAPPERS.contains(wrapper.getClass().getName());
    }

    /**
     * {@return whether an {@code invokeAny} on {@code executor} looks at each task that fails before it goes on}
     * {@code AbstractExecutorService}'s does. The others wait for the first value, or for the last failure.
     */
    static boolean looksAtEachFailure(ExecutorService executor) {
        Executor behind = behind(executor);
        return behind == null || (behind instanceof AbstractExecutorService && !(behind instanceof ForkJoinPool));
    }

    /**
     * The acquire half of a completion this thread observed: what a woven {@code complete}
     * released to {@code future}, and what the task this thread submitted behind it did.
     *
     * <p>Only a {@code CompletableFuture} is completed through a hook, so only one is looked up:
     * the lookup costs a key, and an executor's future would pay it on every get for nothing.
     */
    private static void completionObserved(Object future) {
        observed(future, Submissions.forget(future));
    }

    /** As {@link #completionObserved} for a wait that threw because {@code future} was cancelled: its work may run on. */
    private static void cancellationObserved(Future<?> future) {
        Submissions.forget(future);
        HappensBefore.acquire(future); // what a woven cancel released (#2288)
    }

    /** What {@link #completionObserved} does, given the work known to be behind {@code future}. */
    static void observed(Object future, @Nullable Handed handed) {
        if (FinishedFutures.isCancelled(future)) {
            // Done, but not by its work, which may be running still (#2278 review); a woven cancel released (#2288).
            HappensBefore.acquire(future);
            return;
        }
        if (future instanceof FutureTask) {
            if (futureTaskRunDirectly) {
                // A task its caller ran itself released at the end of that run (#1307).
                awaitDirectRun(future);
                HappensBefore.acquire(future);
            }
            // A task a woven new Thread(task) ran is ordered by that thread's end (#1350).
            joinThreadThatRan(future);
        }
        FinishedFutures.observed(future, handed);
    }

    /** Ids for the pooled tasks the run hands over, one per task execution (#995). */
    private static final AtomicLong NEXT_TASK = new AtomicLong();

    /** The id of the handed task running on this thread, or 0 outside one (#995). */
    private static final ThreadLocal<long[]> RUNNING_TASK = ThreadLocal.withInitial(() -> new long[1]);

    /** {@return the id of the task this thread was running before}, after starting a new one */
    static long enterTask() {
        long[] running = RUNNING_TASK.get();
        long before = running[0];
        running[0] = NEXT_TASK.incrementAndGet();
        return before;
    }

    /** {@return the id of the handed task running on this thread, or 0 outside one} */
    static long runningTask() {
        return RUNNING_TASK.get()[0];
    }

    /** Restores the task id {@link #enterTask()} replaced. */
    static void leaveTask(long before) {
        RUNNING_TASK.get()[0] = before;
    }

    /**
     * Weaves {@code ThreadLocal.get()}: inside a pooled task the run handed over, the read is
     * recorded on {@code THREAD_LOCAL_LEAKS} with the task, so a value an earlier task on the thread
     * set and left behind is told from this task's own (#995).
     *
     * @param receiver the thread-local
     * @return what the get returns
     * @since 1.13.2
     */
    public static @Nullable Object threadLocalGet(ThreadLocal<?> receiver) {
        ControlledSchedule.point();
        Object value = receiver.get();
        long task = RUNNING_TASK.get()[0];
        if (task != 0) {
            ThreadLocalMonitor monitor = AsyncTestContext.currentThreadLocalMonitor();
            if (monitor != null) {
                monitor.agentTaskRead(receiver, task);
            }
        }
        AgentContextHooks.threadLocalRead(receiver, value); // an inheritable one, for #2187
        return value;
    }

    /**
     * Weaves {@code ThreadLocal.set(Object)}, as {@link #threadLocalGet}: inside a pooled task the
     * set is recorded with the task (#995).
     *
     * @param receiver the thread-local
     * @param value    the value to set
     * @since 1.13.2
     */
    public static void threadLocalSet(ThreadLocal<?> receiver, @Nullable Object value) {
        threadLocalSet(receiver, value, null);
    }

    /**
     * Weaves {@code ThreadLocal.set(Object)} with the place of the call (#1828).
     *
     * @param receiver the thread-local
     * @param value    the value to set
     * @param callSite where the call is, as the agent wove it
     * @since 1.17.0
     */
    @SuppressWarnings("unchecked")
    public static void threadLocalSet(ThreadLocal<?> receiver, @Nullable Object value,
                                      @Nullable String callSite) {
        ControlledSchedule.point();
        ((ThreadLocal<Object>) receiver).set(value);
        AgentContextHooks.threadLocalWritten(receiver, false); // an inheritable one, for #2187
        long task = RUNNING_TASK.get()[0];
        if (task != 0) {
            ThreadLocalMonitor monitor = AsyncTestContext.currentThreadLocalMonitor();
            if (monitor != null) {
                monitor.agentTaskSet(receiver, task, callSite);
            }
        }
    }

    /**
     * Weaves {@code ThreadLocal.remove()}: the next task on this thread starts clean (#995).
     *
     * @param receiver the thread-local
     * @since 1.13.2
     */
    public static void threadLocalRemove(ThreadLocal<?> receiver) {
        ControlledSchedule.point();
        receiver.remove();
        AgentContextHooks.threadLocalWritten(receiver, true); // an inheritable one, for #2187
        ThreadLocalMonitor monitor = AsyncTestContext.currentThreadLocalMonitor();
        if (monitor != null) {
            monitor.agentRemove(receiver);
        }
    }

    /**
     * A woven read of an {@code AtomicInteger} or {@code AtomicLong} (#1157).
     *
     * @param atomic the atomic the call site read
     */
    public static void atomicRead(Object atomic) {
        AtomicNonAtomicUpdateDetector detector = AsyncTestContext.currentAtomicNonAtomicUpdateDetector();
        if (detector != null) {
            detector.agentRead(atomic);
        }
    }

    /**
     * A woven plain store to one of those atomics (#1157).
     *
     * @param atomic the atomic the call site wrote
     */
    public static void atomicStored(Object atomic) {
        AtomicNonAtomicUpdateDetector detector = AsyncTestContext.currentAtomicNonAtomicUpdateDetector();
        if (detector != null) {
            detector.agentStore(atomic);
        }
    }

    /**
     * A woven add to an {@code AtomicInteger}, made (#1950): an add that found 0 may open a
     * work-in-progress gate for the schedule that follows it, and a negative add on a gated
     * counter is its drain taking work off. Not an operation: the add hook that calls this has
     * already made it, and this records it from any thread, run or not.
     *
     * @param counter  the woven call's receiver; its identity keys the gate
     * @param previous its value before the add
     * @param delta    what was added
     */
    public static void counterAdded(AtomicInteger counter, int previous, int delta) {
        if (MissedSignalDetector.agentCounterAdded(counter, previous, delta)) {
            watchDrain(counter);
        }
    }

    /**
     * A woven swap, update or store of an {@code AtomicInteger} that landed and changed its value
     * (#2105): on a counter that already gates a drain it counts as the add it made; it opens no
     * gate and is not remembered for a schedule after it.
     *
     * @param counter  the woven call's receiver
     * @param previous its value before the swap, or the value a store's hook read just before it
     * @param next     the value it stored
     */
    public static void counterSwapped(AtomicInteger counter, int previous, int next) {
        if (MissedSignalDetector.agentCounterSwapped(counter, previous, next)) {
            watchDrain(counter);
        }
    }

    /**
     * {@link #counterAdded} for an {@code int} field an {@code AtomicIntegerFieldUpdater} moves
     * (#2105), the counter Reactor's operators and other hand-rolled drains keep as {@code WIP}.
     *
     * @param receiver the object whose field the woven call moved
     * @param updater  the updater the call site invoked
     * @param previous the field's value before the add
     * @param delta    what was added
     */
    public static void fieldCounterAdded(Object receiver, AtomicIntegerFieldUpdater<?> updater, int previous,
            int delta) {
        Object gate = MissedSignalDetector.agentUpdaterAdded(receiver, updater, previous, delta);
        if (gate != null) {
            watchDrain(gate);
        }
    }

    /**
     * {@link #counterSwapped} for an {@code int} field an {@code AtomicIntegerFieldUpdater} moves
     * (#2105).
     *
     * @param receiver the object whose field the woven call moved
     * @param updater  the updater the call site invoked
     * @param previous the field's value before the swap
     * @param next     the value it stored
     */
    public static void fieldCounterSwapped(Object receiver, AtomicIntegerFieldUpdater<?> updater, int previous,
            int next) {
        Object gate = MissedSignalDetector.agentUpdaterSwapped(receiver, updater, previous, next);
        if (gate != null) {
            watchDrain(gate);
        }
    }

    /**
     * {@link #counterAdded} for an {@code AtomicLong} counter (#2105).
     *
     * @param counter  the woven call's receiver; its identity keys the gate
     * @param previous its value before the add
     * @param delta    what was added
     */
    public static void longCounterAdded(AtomicLong counter, long previous, long delta) {
        if (MissedSignalDetector.agentLongCounterAdded(counter, previous, delta)) {
            watchDrain(counter);
        }
    }

    /**
     * {@link #counterSwapped} for an {@code AtomicLong} counter (#2105).
     *
     * @param counter  the woven call's receiver
     * @param previous its value before the swap
     * @param next     the value it stored
     */
    public static void longCounterSwapped(AtomicLong counter, long previous, long next) {
        if (MissedSignalDetector.agentLongCounterSwapped(counter, previous, next)) {
            watchDrain(counter);
        }
    }

    /**
     * {@link #fieldCounterAdded} for a {@code long} field an {@code AtomicLongFieldUpdater} moves (#2105).
     *
     * @param receiver the object whose field the woven call moved
     * @param updater  the updater the call site invoked
     * @param previous the field's value before the add
     * @param delta    what was added
     */
    public static void longFieldCounterAdded(Object receiver, AtomicLongFieldUpdater<?> updater, long previous,
            long delta) {
        Object gate = MissedSignalDetector.agentLongUpdaterAdded(receiver, updater, previous, delta);
        if (gate != null) {
            watchDrain(gate);
        }
    }

    /**
     * {@link #fieldCounterSwapped} for a {@code long} field an {@code AtomicLongFieldUpdater} moves (#2105).
     *
     * @param receiver the object whose field the woven call moved
     * @param updater  the updater the call site invoked
     * @param previous the field's value before the swap
     * @param next     the value it stored
     */
    public static void longFieldCounterSwapped(Object receiver, AtomicLongFieldUpdater<?> updater, long previous,
            long next) {
        Object gate = MissedSignalDetector.agentLongUpdaterSwapped(receiver, updater, previous, next);
        if (gate != null) {
            watchDrain(gate);
        }
    }

    /**
     * {@return the counter a schedule of {@code task} is gated by, made ahead of the call, which the
     * run of the calling thread now watches, or {@code null}}
     *
     * <p>{@code execute}, both {@code submit(Runnable)} forms and an immediate {@code schedule}
     * gate a work-in-progress drain alike (#1950, #2105); a {@code Callable} is no drain.
     */
    private static @Nullable Object drainScheduled(Executor receiver, @Nullable Runnable task) {
        Object gated = task == null ? null : MissedSignalDetector.agentTaskGated(receiver, task);
        if (gated != null) {
            watchDrain(gated);
        }
        return gated;
    }

    /**
     * A delayed schedule the scheduler accepted answers the add before it and defers the gate of a
     * drain that re-arms itself with it (#2105), including {@code pass}, the gate the calling
     * thread's pass runs for, when the task re-arms it (#2148).
     */
    private static void drainDeferred(@Nullable Runnable task, long delay, @Nullable TimeUnit unit,
            @Nullable Object pass) {
        if (task == null || unit == null) {
            MissedSignalDetector.agentScheduleAnswered();
        } else {
            MissedSignalDetector.agentScheduleDeferred(task, unit.toNanos(delay), pass);
        }
    }

    /**
     * {@return {@code accepted}, once a schedule that gates no drain has returned it} The add before
     * the call is answered then (#2105), so a call that throws leaves the add for a fallback
     * {@code execute} in its catch.
     */
    private static <T> T answered(T accepted) {
        MissedSignalDetector.agentScheduleAnswered();
        return accepted;
    }

    /**
     * {@return {@code stage}, once a stage call that gates no drain has returned it} The add before
     * the call is answered then, as {@link #answered(Object)} answers it, unless the stage came back
     * already failed by a {@code RejectedExecutionException} (#2154): the JDK catches an executor's
     * refusal and fails the stage rather than throw, so that stage is treated as a call that threw,
     * and the add is left for a fallback {@code execute}. The stage is probed only when an add was
     * set aside for the call. Two other calls read the same and leave the add too: a task the
     * executor ran that itself failed with that exception before this check, and a stage whose
     * upstream had already failed with it and that ends failed with it (the success-only forms
     * fail it without calling the executor; whenComplete, handle, exceptionally and the both-forms
     * hand it to the executor first).
     */
    private static <F extends CompletableFuture<?>> F answered(F stage) {
        if (MissedSignalDetector.agentHasSetAside() && refused(stage)) {
            MissedSignalDetector.agentScheduleThrew();
        } else {
            MissedSignalDetector.agentScheduleAnswered();
        }
        return stage;
    }

    /**
     * {@return whether {@code stage} is already failed by a {@code RejectedExecutionException}}
     * Never throws: a minimal stage ({@code completedStage} and the stages derived from it) refuses
     * {@code isCompletedExceptionally} and {@code getNow}, so it is read through the copy
     * {@code toCompletableFuture} makes, and anything else a stage subclass throws reads as not
     * refused (#2154 review). That copy is not free: it allocates a future, and on a minimal stage
     * still pending also adds a relay completion to the stage, once per such call made after an add.
     */
    private static boolean refused(CompletableFuture<?> stage) {
        try {
            CompletableFuture<?> probed = stage;
            try {
                if (!probed.isCompletedExceptionally()) {
                    return false;
                }
            } catch (UnsupportedOperationException minimal) {
                probed = stage.toCompletableFuture();
                if (!probed.isCompletedExceptionally()) {
                    return false;
                }
            }
            probed.getNow(null);
            return false;
        } catch (CompletionException e) {
            return e.getCause() instanceof RejectedExecutionException;
        } catch (RuntimeException e) { // NOPMD AvoidCatchingGenericException - a probe must not change the call's outcome
            return false;
        }
    }

    /**
     * Withdraws the gate {@link #drainScheduled} opened for a call that threw: the executor refused
     * the task, so nothing drains through that schedule.
     */
    private static void scheduleRefused(@Nullable Object gated) {
        if (gated != null) {
            MissedSignalDetector.agentScheduleRefused(gated);
        }
    }

    /**
     * A woven store of {@code 0} or {@code 1} to a volatile field, which may be a {@code boolean} stop
     * flag (#2046); see {@link MissedSignalDetector#agentFlagStored}.
     *
     * @param owner the object whose field was written, or the declaring class for a static field
     * @param set   whether the store wrote {@code 1}
     * @param field the field, {@code declaringClass.name}
     * @since 1.17.0
     */
    public static void flagStored(@Nullable Object owner, boolean set, String field) {
        if (owner == null || !(set || MissedSignalDetector.anyFlagSet())) {
            return; // a clear before any run set a flag clears nothing followed
        }
        MissedSignalDetector detector = AsyncTestContext.currentMissedSignalDetector();
        if (detector != null) {
            detector.agentFlagStored(owner, set, field);
        }
    }

    /**
     * A woven read of {@code 0} or {@code 1} from a volatile field (#2046); see
     * {@link MissedSignalDetector#agentFlagLoaded}.
     *
     * @param owner the object whose field was read, or the declaring class for a static field
     * @param set   whether the read returned {@code 1}
     * @param field the field, {@code declaringClass.name}
     * @since 1.17.0
     */
    public static void flagLoaded(@Nullable Object owner, boolean set, String field) {
        MissedSignalDetector detector = AsyncTestContext.currentMissedSignalDetector();
        if (detector != null) {
            detector.agentFlagLoaded(owner, set, field);
        }
    }

    /** Has the run of the calling thread, if it has one, judge a gated counter at its analysis. */
    private static void watchDrain(Object counter) {
        MissedSignalDetector detector = AsyncTestContext.currentMissedSignalDetector();
        if (detector != null) {
            detector.agentWatch(counter);
        }
    }

    /**
     * A woven arithmetic update of one of those atomics, the act half of a check-then-act when this
     * thread read the atomic just before (#1249).
     *
     * @param atomic the atomic the call site updated
     */
    public static void atomicIncremented(Object atomic) {
        AtomicNonAtomicUpdateDetector detector = AsyncTestContext.currentAtomicNonAtomicUpdateDetector();
        if (detector != null) {
            detector.agentIncrement(atomic);
        }
    }

    /**
     * A woven read of a field through an updater, {@link #atomicRead} for a slot that is not an
     * object of its own (#1275): tracked by the field's key, so every updater and every call
     * reaching the same field of the same object meet.
     *
     * @param receiver the object whose field was read
     * @param field    the field, {@code declaringClass.name}; {@code null} or empty when the
     *                 updater could not say, which records nothing
     */
    public static void updaterRead(Object receiver, @Nullable String field) {
        AtomicNonAtomicUpdateDetector detector = AsyncTestContext.currentAtomicNonAtomicUpdateDetector();
        if (detector != null && receiver != null && field != null && !field.isEmpty()) {
            detector.agentRead(HappensBefore.fieldKey(receiver, field), field, receiver);
        }
    }

    /**
     * A woven arithmetic update of a field through an updater, {@link #atomicIncremented} for a
     * slot that is not an object of its own (#1275).
     *
     * @param receiver the object whose field was updated
     * @param field    the field, as {@link #updaterRead} takes it
     */
    public static void updaterIncremented(Object receiver, @Nullable String field) {
        AtomicNonAtomicUpdateDetector detector = AsyncTestContext.currentAtomicNonAtomicUpdateDetector();
        if (detector != null && receiver != null && field != null && !field.isEmpty()) {
            detector.agentIncrement(HappensBefore.fieldKey(receiver, field), field, receiver);
        }
    }

    /**
     * A woven atomic swap of a field through an updater, which ends a pending read, as
     * {@link #atomicSwapped} does for an atomic (#1275).
     *
     * @param receiver the object whose field was swapped
     * @param field    the field, as {@link #updaterRead} takes it
     */
    public static void updaterSwapped(Object receiver, @Nullable String field) {
        AtomicNonAtomicUpdateDetector detector = AsyncTestContext.currentAtomicNonAtomicUpdateDetector();
        if (detector != null && receiver != null && field != null && !field.isEmpty()) {
            detector.agentSwap(HappensBefore.fieldKey(receiver, field), field);
        }
    }

    /**
     * A woven plain store to a field through an updater, as {@link #atomicStored} records one to
     * an atomic (#1275).
     *
     * @param receiver the object whose field was written
     * @param field    the field, as {@link #updaterRead} takes it
     */
    public static void updaterStored(Object receiver, @Nullable String field) {
        AtomicNonAtomicUpdateDetector detector = AsyncTestContext.currentAtomicNonAtomicUpdateDetector();
        if (detector != null && receiver != null && field != null && !field.isEmpty()) {
            detector.agentStore(HappensBefore.fieldKey(receiver, field), field, receiver);
        }
    }

    /**
     * A woven store to an {@code AtomicReference} (#1174). Only a stored object can have been built
     * from the read, so an enum or a {@code Boolean}, which is a status, or {@code null}, ends the
     * read instead.
     *
     * @param reference the reference the call site wrote
     * @param stored    what it stored
     */
    public static void atomicReferenceStored(Object reference, @Nullable Object stored) {
        AtomicNonAtomicUpdateDetector detector = AsyncTestContext.currentAtomicNonAtomicUpdateDetector();
        if (detector != null) {
            detector.agentReferenceStore(reference, stored);
        }
    }

    /**
     * A woven {@code AtomicReference.compareAndSet} that succeeded, storing {@code value} (#1961).
     *
     * @param slot  the reference the call site swapped
     * @param value what it stored
     */
    public static void atomicPublished(Object slot, @Nullable Object value) {
        AtomicNonAtomicUpdateDetector detector = AsyncTestContext.currentAtomicNonAtomicUpdateDetector();
        if (detector != null) {
            detector.agentPublished(slot, value);
        }
    }

    /**
     * A woven {@code AtomicReference} store or update that is not a compareAndSet (#1961).
     *
     * @param slot the reference the call site stored into
     */
    public static void atomicReplaced(Object slot) {
        AtomicNonAtomicUpdateDetector detector = AsyncTestContext.currentAtomicNonAtomicUpdateDetector();
        if (detector != null) {
            detector.agentReplaced(slot);
        }
    }

    /**
     * A woven {@code AtomicReference} read that returned {@code value} (#1961).
     *
     * @param slot  the reference the call site read
     * @param value what it returned
     */
    public static void atomicObserved(Object slot, @Nullable Object value) {
        AtomicNonAtomicUpdateDetector detector = AsyncTestContext.currentAtomicNonAtomicUpdateDetector();
        if (detector != null) {
            detector.agentObserved(slot, value);
        }
    }

    /**
     * A woven atomic update of one of those atomics, which needs no read before it (#1157).
     *
     * @param atomic the atomic the call site updated
     */
    public static void atomicSwapped(Object atomic) {
        AtomicNonAtomicUpdateDetector detector = AsyncTestContext.currentAtomicNonAtomicUpdateDetector();
        if (detector != null) {
            detector.agentSwap(atomic);
        }
    }

    /**
     * Snapshots the MDC at the start of a pooled task the run handed over, for
     * {@code MDC_CONTEXT_LEAK} (#995): a key the task leaves behind is in the end snapshot and not in
     * this one. Inside the loan, so the detector is the submitting run's.
     */
    static void mdcAtTaskStart() {
        MdcContextLeakDetector detector = AsyncTestContext.currentMdcContextLeakDetector();
        if (detector != null) {
            detector.recordTaskStart(Thread.currentThread(), mdcCopy());
        }
    }

    /** The end of the task {@link #mdcAtTaskStart()} began, before the loan is returned (#995). */
    static void mdcAtTaskEnd() {
        MdcContextLeakDetector detector = AsyncTestContext.currentMdcContextLeakDetector();
        if (detector != null) {
            detector.recordTaskEnd(Thread.currentThread(), mdcCopy());
        }
    }

    /** {@code MDC.getCopyOfContextMap()}, or {@code null} where the backend refuses. */
    static @Nullable Map<String, String> mdcCopy() {
        try {
            return org.slf4j.MDC.getCopyOfContextMap();
        } catch (RuntimeException | LinkageError e) { // NOPMD - a broken backend must not fail the task
            return Map.of();
        }
    }
}
