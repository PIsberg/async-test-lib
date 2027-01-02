package se.deversity.asynctest.agent;

import java.nio.charset.Charset;
import java.util.Date;
import java.time.Duration;
import java.util.function.Predicate;
import java.util.Collection;
import java.util.List;
import java.util.Timer;
import java.util.TimerTask;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.Comparator;
import java.util.function.BinaryOperator;
import java.util.stream.Collector;
import java.util.function.BiFunction;
import java.util.function.BiConsumer;
import java.util.concurrent.CompletionService;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Exchanger;
import java.util.concurrent.Phaser;
import java.util.concurrent.Executor;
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
import java.util.function.IntUnaryOperator;
import java.util.function.IntPredicate;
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
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import se.deversity.asynctest.agent.SubstitutionTable.Entry;

/** The rows for {@code java.util.concurrent}, whose hooks are {@code AgentConcurrencyUtilHooks}. */
final class ConcurrencyUtilSubstitutionTable {

    private ConcurrencyUtilSubstitutionTable() {
    }

    /**
     * The coordination table: {@code java.util.concurrent} primitives whose protocol can be
     * misused.
     *
     * <p>Sharing is the point of these objects, so unlike the shared-instance table what matters
     * is the operation and its outcome. {@code offer} and the timed {@code await} return a
     * boolean that callers routinely discard, and that discarded boolean is the whole finding.
     *
     * <p>These are plumbing rather than domain types: a test author does not think to instrument
     * a latch three layers down in the class under test, which is why the detectors for them were
     * effectively unreachable before the substitution existed.
     */
    static final List<Entry> CONCURRENCY_ENTRIES = SubstitutionTable.withNarrowed(List.of(
            Entry.call(Semaphore.class, "acquire", "acquire"),
            Entry.call(Semaphore.class, "tryAcquire", "tryAcquire"),
            Entry.call(Semaphore.class, "release", "release"),
            // The permit-count and timed overloads. A pool sized in permits was invisible, and
            // each permit is recorded separately so that acquire(3)/release(1) reads as the leak
            // of two that it is (#434).
            Entry.call(Semaphore.class, "acquire", "acquire", int.class),
            Entry.call(Semaphore.class, "tryAcquire", "tryAcquire", int.class),
            Entry.call(Semaphore.class, "tryAcquire", "tryAcquire", long.class, TimeUnit.class),
            Entry.call(Semaphore.class, "tryAcquire", "tryAcquire",
                    int.class, long.class, TimeUnit.class),
            Entry.call(Semaphore.class, "release", "release", int.class),
            // The uninterruptible acquires and the drain take permits too; unwoven, the release
            // that returned them read as one with no acquisition before it (#1501).
            Entry.call(Semaphore.class, "acquireUninterruptibly", "acquireUninterruptibly"),
            Entry.call(Semaphore.class, "acquireUninterruptibly", "acquireUninterruptibly", int.class),
            Entry.call(Semaphore.class, "drainPermits", "drainPermits"),
            Entry.call(CountDownLatch.class, "countDown", "countDown"),
            Entry.call(CountDownLatch.class, "getCount", "getCount"),
            Entry.call(CountDownLatch.class, "await", "await"),
            // A timeout the caller reads is handled; one it pops is the finding (#1501).
            Entry.call(CountDownLatch.class, "await", "await", long.class, TimeUnit.class)
                    .whenResultTested("awaitResultTested"),
            // A rendezvous the memory model orders: what each party did before await before what
            // every party does after a normal return from the same generation (#1246).
            Entry.call(CyclicBarrier.class, "await", "await"),
            Entry.call(CyclicBarrier.class, "await", "await", long.class, TimeUnit.class),
            // Every arrival in a phase before every return from waiting for it to advance (#1265).
            Entry.call(Phaser.class, "arriveAndAwaitAdvance", "arriveAndAwaitAdvance"),
            Entry.call(Phaser.class, "arrive", "arrive"),
            Entry.call(Phaser.class, "arriveAndDeregister", "arriveAndDeregister"),
            Entry.call(Phaser.class, "awaitAdvance", "awaitAdvance", int.class),
            Entry.call(Phaser.class, "awaitAdvanceInterruptibly", "awaitAdvanceInterruptibly",
                    int.class),
            Entry.call(Phaser.class, "awaitAdvanceInterruptibly", "awaitAdvanceInterruptibly",
                    int.class, long.class, TimeUnit.class),
            Entry.call(Phaser.class, "getPhase", "getPhase"),
            Entry.call(Phaser.class, "isTerminated", "isTerminated"),
            // The boolean a caller discards is the finding (#454): the POP after either offer
            // becomes a call to offerResultDiscarded, and a branch, store or return is left alone.
            Entry.call(BlockingQueue.class, "offer", "offer", Object.class)
                    .whenResultDiscarded("offerResultDiscarded"),
            Entry.call(BlockingQueue.class, "poll", "poll"),
            Entry.call(BlockingQueue.class, "put", "put", Object.class),
            // A Timer runs its tasks on a thread the JDK starts, so the task is recorded at the
            // schedule and TimerTaskWeaver's hooks attribute that thread while it runs it (#1351).
            Entry.call(Timer.class, "schedule", "timerSchedule", TimerTask.class, long.class),
            Entry.call(Timer.class, "schedule", "timerSchedule", TimerTask.class, Date.class),
            Entry.call(Timer.class, "schedule", "timerSchedule", TimerTask.class, long.class, long.class),
            Entry.call(Timer.class, "schedule", "timerSchedule", TimerTask.class, Date.class, long.class),
            Entry.call(Timer.class, "scheduleAtFixedRate", "timerScheduleAtFixedRate",
                    TimerTask.class, long.class, long.class),
            Entry.call(Timer.class, "scheduleAtFixedRate", "timerScheduleAtFixedRate",
                    TimerTask.class, Date.class, long.class),
            // The timed forms are what production code reaches for, and neither was woven (#434).
            Entry.call(BlockingQueue.class, "offer", "offer",
                    Object.class, long.class, TimeUnit.class)
                    .whenResultDiscarded("offerResultDiscarded"),
            Entry.call(BlockingQueue.class, "poll", "poll", long.class, TimeUnit.class),
            // take hands the head over like poll, and drainTo empties the queue without naming
            // the elements; unwoven, both left stale offers on record (#664).
            Entry.call(BlockingQueue.class, "take", "take"),
            Entry.call(BlockingQueue.class, "drainTo", "drainTo", Collection.class),
            Entry.call(BlockingQueue.class, "drainTo", "drainTo", Collection.class,
                    int.class),
            // The hand-offs the happens-before model names and nothing else observed (#741): a
            // completion before the join or get that sees it, a submission before its task and
            // the task before its get, each side of an exchange before its partner's return. The
            // Future.get rows match a CompletableFuture.get too, which is the same method.
            Entry.call(CompletableFuture.class, "complete", "complete", Object.class),
            Entry.call(CompletableFuture.class, "completeExceptionally", "completeExceptionally",
                    Throwable.class),
            Entry.call(CompletableFuture.class, "obtrudeValue", "obtrudeValue", Object.class),
            Entry.call(CompletableFuture.class, "obtrudeException", "obtrudeException",
                    Throwable.class),
            Entry.call(CompletableFuture.class, "join", "join"),
            // A dependent stage function runs wrapped, so the thread that runs it is ordered
            // after the registering thread and the completion it follows, and a join of the
            // stage after it (#741). A CompletableFuture never hands its functions back, so the
            // wrapper cannot be seen. A call typed against CompletionStage has a descriptor of its
            // own, so it gets entries of its own; their hooks wrap only for a CompletableFuture.
            Entry.call(CompletableFuture.class, "thenApply", "thenApply", Function.class),
            Entry.call(CompletableFuture.class, "thenApplyAsync", "thenApplyAsync", Function.class),
            Entry.call(CompletableFuture.class, "thenApplyAsync", "thenApplyAsync",
                    Function.class, Executor.class),
            Entry.call(CompletableFuture.class, "thenAccept", "thenAccept", Consumer.class),
            Entry.call(CompletableFuture.class, "thenAcceptAsync", "thenAcceptAsync",
                    Consumer.class),
            Entry.call(CompletableFuture.class, "thenAcceptAsync", "thenAcceptAsync",
                    Consumer.class, Executor.class),
            Entry.call(CompletableFuture.class, "thenRun", "thenRun", Runnable.class),
            Entry.call(CompletableFuture.class, "thenRunAsync", "thenRunAsync", Runnable.class),
            Entry.call(CompletableFuture.class, "thenRunAsync", "thenRunAsync",
                    Runnable.class, Executor.class),
            Entry.call(CompletableFuture.class, "thenCombine", "thenCombine",
                    CompletionStage.class, BiFunction.class),
            Entry.call(CompletableFuture.class, "thenCombineAsync", "thenCombineAsync",
                    CompletionStage.class, BiFunction.class),
            Entry.call(CompletableFuture.class, "thenCombineAsync", "thenCombineAsync",
                    CompletionStage.class, BiFunction.class, Executor.class),
            Entry.call(CompletableFuture.class, "thenAcceptBoth", "thenAcceptBoth",
                    CompletionStage.class, BiConsumer.class),
            Entry.call(CompletableFuture.class, "thenAcceptBothAsync", "thenAcceptBothAsync",
                    CompletionStage.class, BiConsumer.class),
            Entry.call(CompletableFuture.class, "thenAcceptBothAsync", "thenAcceptBothAsync",
                    CompletionStage.class, BiConsumer.class, Executor.class),
            Entry.call(CompletableFuture.class, "runAfterBoth", "runAfterBoth",
                    CompletionStage.class, Runnable.class),
            Entry.call(CompletableFuture.class, "runAfterBothAsync", "runAfterBothAsync",
                    CompletionStage.class, Runnable.class),
            Entry.call(CompletableFuture.class, "runAfterBothAsync", "runAfterBothAsync",
                    CompletionStage.class, Runnable.class, Executor.class),
            Entry.call(CompletableFuture.class, "applyToEither", "applyToEither",
                    CompletionStage.class, Function.class),
            Entry.call(CompletableFuture.class, "applyToEitherAsync", "applyToEitherAsync",
                    CompletionStage.class, Function.class),
            Entry.call(CompletableFuture.class, "applyToEitherAsync", "applyToEitherAsync",
                    CompletionStage.class, Function.class, Executor.class),
            Entry.call(CompletableFuture.class, "acceptEither", "acceptEither",
                    CompletionStage.class, Consumer.class),
            Entry.call(CompletableFuture.class, "acceptEitherAsync", "acceptEitherAsync",
                    CompletionStage.class, Consumer.class),
            Entry.call(CompletableFuture.class, "acceptEitherAsync", "acceptEitherAsync",
                    CompletionStage.class, Consumer.class, Executor.class),
            Entry.call(CompletableFuture.class, "runAfterEither", "runAfterEither",
                    CompletionStage.class, Runnable.class),
            Entry.call(CompletableFuture.class, "runAfterEitherAsync", "runAfterEitherAsync",
                    CompletionStage.class, Runnable.class),
            Entry.call(CompletableFuture.class, "runAfterEitherAsync", "runAfterEitherAsync",
                    CompletionStage.class, Runnable.class, Executor.class),
            Entry.call(CompletableFuture.class, "thenCompose", "thenCompose", Function.class),
            Entry.call(CompletableFuture.class, "thenComposeAsync", "thenComposeAsync",
                    Function.class),
            Entry.call(CompletableFuture.class, "thenComposeAsync", "thenComposeAsync",
                    Function.class, Executor.class),
            Entry.call(CompletableFuture.class, "whenComplete", "whenComplete", BiConsumer.class),
            Entry.call(CompletableFuture.class, "whenCompleteAsync", "whenCompleteAsync",
                    BiConsumer.class),
            Entry.call(CompletableFuture.class, "whenCompleteAsync", "whenCompleteAsync",
                    BiConsumer.class, Executor.class),
            Entry.call(CompletableFuture.class, "handle", "handle", BiFunction.class),
            Entry.call(CompletableFuture.class, "handleAsync", "handleAsync", BiFunction.class),
            Entry.call(CompletableFuture.class, "handleAsync", "handleAsync",
                    BiFunction.class, Executor.class),
            Entry.call(CompletableFuture.class, "exceptionally", "exceptionally", Function.class),
            Entry.call(CompletableFuture.class, "exceptionallyAsync", "exceptionallyAsync",
                    Function.class),
            Entry.call(CompletableFuture.class, "exceptionallyAsync", "exceptionallyAsync",
                    Function.class, Executor.class),
            Entry.call(CompletableFuture.class, "exceptionallyCompose", "exceptionallyCompose",
                    Function.class),
            Entry.call(CompletableFuture.class, "exceptionallyComposeAsync", "exceptionallyComposeAsync",
                    Function.class),
            Entry.call(CompletableFuture.class, "exceptionallyComposeAsync", "exceptionallyComposeAsync",
                    Function.class, Executor.class),
            // A task the caller runs itself, with no executor to wrap it (#1307).
            Entry.call(FutureTask.class, "run", "futureTaskRun"),
            Entry.call(Future.class, "get", "get"),
            Entry.call(Future.class, "get", "get", long.class, TimeUnit.class),
            // A poll that answered true read the completion, as a get would have.
            Entry.call(Future.class, "isDone", "isDone"),
            Entry.call(Future.class, "isCancelled", "isCancelled"),
            Entry.call(Future.class, "state", "state"),
            Entry.call(Future.class, "resultNow", "resultNow"),
            Entry.call(Future.class, "exceptionNow", "exceptionNow"),
            Entry.call(CompletableFuture.class, "getNow", "getNow", Object.class),
            Entry.call(CompletableFuture.class, "isCompletedExceptionally", "isCompletedExceptionally"),
            // Whoever finds the future cancelled comes after the thread that cancelled it (#2288).
            Entry.call(Future.class, "cancel", "cancel", boolean.class),
            Entry.call(CompletionStage.class, "thenApply", "thenApply", Function.class),
            Entry.call(CompletionStage.class, "thenApplyAsync", "thenApplyAsync", Function.class),
            Entry.call(CompletionStage.class, "thenApplyAsync", "thenApplyAsync",
                    Function.class, Executor.class),
            Entry.call(CompletionStage.class, "thenAccept", "thenAccept", Consumer.class),
            Entry.call(CompletionStage.class, "thenAcceptAsync", "thenAcceptAsync", Consumer.class),
            Entry.call(CompletionStage.class, "thenAcceptAsync", "thenAcceptAsync",
                    Consumer.class, Executor.class),
            Entry.call(CompletionStage.class, "thenRun", "thenRun", Runnable.class),
            Entry.call(CompletionStage.class, "thenRunAsync", "thenRunAsync", Runnable.class),
            Entry.call(CompletionStage.class, "thenRunAsync", "thenRunAsync",
                    Runnable.class, Executor.class),
            Entry.call(CompletionStage.class, "thenCombine", "thenCombine",
                    CompletionStage.class, BiFunction.class),
            Entry.call(CompletionStage.class, "thenCombineAsync", "thenCombineAsync",
                    CompletionStage.class, BiFunction.class),
            Entry.call(CompletionStage.class, "thenCombineAsync", "thenCombineAsync",
                    CompletionStage.class, BiFunction.class, Executor.class),
            Entry.call(CompletionStage.class, "thenAcceptBoth", "thenAcceptBoth",
                    CompletionStage.class, BiConsumer.class),
            Entry.call(CompletionStage.class, "thenAcceptBothAsync", "thenAcceptBothAsync",
                    CompletionStage.class, BiConsumer.class),
            Entry.call(CompletionStage.class, "thenAcceptBothAsync", "thenAcceptBothAsync",
                    CompletionStage.class, BiConsumer.class, Executor.class),
            Entry.call(CompletionStage.class, "runAfterBoth", "runAfterBoth",
                    CompletionStage.class, Runnable.class),
            Entry.call(CompletionStage.class, "runAfterBothAsync", "runAfterBothAsync",
                    CompletionStage.class, Runnable.class),
            Entry.call(CompletionStage.class, "runAfterBothAsync", "runAfterBothAsync",
                    CompletionStage.class, Runnable.class, Executor.class),
            Entry.call(CompletionStage.class, "applyToEither", "applyToEither",
                    CompletionStage.class, Function.class),
            Entry.call(CompletionStage.class, "applyToEitherAsync", "applyToEitherAsync",
                    CompletionStage.class, Function.class),
            Entry.call(CompletionStage.class, "applyToEitherAsync", "applyToEitherAsync",
                    CompletionStage.class, Function.class, Executor.class),
            Entry.call(CompletionStage.class, "acceptEither", "acceptEither",
                    CompletionStage.class, Consumer.class),
            Entry.call(CompletionStage.class, "acceptEitherAsync", "acceptEitherAsync",
                    CompletionStage.class, Consumer.class),
            Entry.call(CompletionStage.class, "acceptEitherAsync", "acceptEitherAsync",
                    CompletionStage.class, Consumer.class, Executor.class),
            Entry.call(CompletionStage.class, "runAfterEither", "runAfterEither",
                    CompletionStage.class, Runnable.class),
            Entry.call(CompletionStage.class, "runAfterEitherAsync", "runAfterEitherAsync",
                    CompletionStage.class, Runnable.class),
            Entry.call(CompletionStage.class, "runAfterEitherAsync", "runAfterEitherAsync",
                    CompletionStage.class, Runnable.class, Executor.class),
            Entry.call(CompletionStage.class, "thenCompose", "thenCompose", Function.class),
            Entry.call(CompletionStage.class, "thenComposeAsync", "thenComposeAsync",
                    Function.class),
            Entry.call(CompletionStage.class, "thenComposeAsync", "thenComposeAsync",
                    Function.class, Executor.class),
            Entry.call(CompletionStage.class, "whenComplete", "whenComplete", BiConsumer.class),
            Entry.call(CompletionStage.class, "whenCompleteAsync", "whenCompleteAsync",
                    BiConsumer.class),
            Entry.call(CompletionStage.class, "whenCompleteAsync", "whenCompleteAsync",
                    BiConsumer.class, Executor.class),
            Entry.call(CompletionStage.class, "handle", "handle", BiFunction.class),
            Entry.call(CompletionStage.class, "handleAsync", "handleAsync", BiFunction.class),
            Entry.call(CompletionStage.class, "handleAsync", "handleAsync",
                    BiFunction.class, Executor.class),
            Entry.call(CompletionStage.class, "exceptionally", "exceptionally", Function.class),
            Entry.call(CompletionStage.class, "exceptionallyAsync", "exceptionallyAsync",
                    Function.class),
            Entry.call(CompletionStage.class, "exceptionallyAsync", "exceptionallyAsync",
                    Function.class, Executor.class),
            Entry.call(CompletionStage.class, "exceptionallyCompose", "exceptionallyCompose",
                    Function.class),
            Entry.call(CompletionStage.class, "exceptionallyComposeAsync", "exceptionallyComposeAsync",
                    Function.class),
            Entry.call(CompletionStage.class, "exceptionallyComposeAsync", "exceptionallyComposeAsync",
                    Function.class, Executor.class),
            // A root future the caller pops can never be joined or handled, so a failure of its
            // task reaches nobody; the POP becomes asyncResultDiscarded, as after a submit.
            Entry.staticCall(CompletableFuture.class, "supplyAsync", "supplyAsync", Supplier.class)
                    .whenResultDiscarded("asyncResultDiscarded").namingItsPlace(),
            Entry.staticCall(CompletableFuture.class, "supplyAsync", "supplyAsync", Supplier.class,
                    Executor.class).whenResultDiscarded("asyncResultDiscarded").namingItsPlace(),
            // Work that makes a future done which was there before (#2290).
            Entry.call(CompletableFuture.class, "completeAsync", "completeAsync", Supplier.class),
            Entry.call(CompletableFuture.class, "completeAsync", "completeAsync", Supplier.class, Executor.class),
            // A join on allOf orders the caller after every child, and nothing else says so.
            Entry.staticCall(CompletableFuture.class, "allOf", "allOf", CompletableFuture[].class),
            // A join on anyOf orders the caller after the children that are done by then, and
            // one on a copy after the future copied.
            Entry.staticCall(CompletableFuture.class, "anyOf", "anyOf", CompletableFuture[].class),
            Entry.call(CompletableFuture.class, "copy", "copy"),
            Entry.call(CompletableFuture.class, "minimalCompletionStage", "minimalCompletionStage"),
            Entry.call(CompletionStage.class, "toCompletableFuture", "toCompletableFuture"),
            // The deadline a caller puts on a task a woven supplyAsync or runAsync handed over (#2186).
            Entry.call(CompletableFuture.class, "orTimeout", "orTimeout", long.class, TimeUnit.class),
            Entry.call(CompletableFuture.class, "completeOnTimeout", "completeOnTimeout", Object.class,
                    long.class, TimeUnit.class),
            Entry.staticCall(CompletableFuture.class, "runAsync", "runAsync", Runnable.class)
                    .whenResultDiscarded("asyncResultDiscarded").namingItsPlace(),
            Entry.staticCall(CompletableFuture.class, "runAsync", "runAsync", Runnable.class,
                    Executor.class).whenResultDiscarded("asyncResultDiscarded").namingItsPlace(),
            // The action of a Cleaner, marked while it runs (#2233).
            Entry.call(java.lang.ref.Cleaner.class, "register", "cleanerRegister", Object.class, Runnable.class),
            // execute wraps its task only on the JDK executors that never hand it back; the
            // hook decides by the executor's exact class (#741, #834).
            Entry.call(Executor.class, "execute", "execute", Runnable.class),
            // On a ThreadPoolExecutor inside a run that wrapper sits in the pool's queue (#1155), so
            // these two give the caller back the task it gave and find it by that task.
            Entry.call(ExecutorService.class, "shutdownNow", "shutdownNow"),
            Entry.call(ExecutorService.class, "shutdown", "shutdown"),
            Entry.call(ExecutorService.class, "isShutdown", "isShutdown"),
            // A pool that terminated orders what its wrapped tasks did before the caller (#1266).
            Entry.call(ExecutorService.class, "awaitTermination", "awaitTermination", long.class,
                    TimeUnit.class),
            Entry.call(ExecutorService.class, "isTerminated", "isTerminated"),
            Entry.call(ThreadPoolExecutor.class, "isTerminating", "isTerminating"),
            Entry.call(ForkJoinPool.class, "isTerminating", "isTerminating"),
            // Which make a scheduler that is shut down cancel the tasks it has left (#2294).
            Entry.call(ScheduledThreadPoolExecutor.class, "setExecuteExistingDelayedTasksAfterShutdownPolicy",
                    "setExecuteExistingDelayedTasksAfterShutdownPolicy", boolean.class),
            Entry.call(ScheduledThreadPoolExecutor.class, "setContinueExistingPeriodicTasksAfterShutdownPolicy",
                    "setContinueExistingPeriodicTasksAfterShutdownPolicy", boolean.class),
            Entry.call(ExecutorService.class, "close", "closeExecutor"),
            // A task of a pool that calls these waits on tasks of its own pool (#1175).
            Entry.call(ExecutorService.class, "invokeAll", "invokeAll", Collection.class),
            Entry.call(ExecutorService.class, "invokeAll", "invokeAll", Collection.class, long.class,
                    TimeUnit.class),
            Entry.call(ExecutorService.class, "invokeAny", "invokeAny", Collection.class),
            Entry.call(ExecutorService.class, "invokeAny", "invokeAny", Collection.class, long.class,
                    TimeUnit.class),
            // The futures of these come back through the service, to whoever takes them (#2290).
            Entry.call(CompletionService.class, "submit", "completionSubmit", Callable.class),
            Entry.call(CompletionService.class, "submit", "completionSubmit", Runnable.class, Object.class),
            Entry.call(CompletionService.class, "take", "completionTake"),
            Entry.call(CompletionService.class, "poll", "completionPoll"),
            Entry.call(CompletionService.class, "poll", "completionPoll", long.class, TimeUnit.class),
            Entry.call(ThreadPoolExecutor.class, "remove", "removeFromPool", Runnable.class),
            // ...and woven code reading the queue sees those tasks, not the wrappers (#1173).
            Entry.call(ThreadPoolExecutor.class, "getQueue", "poolQueue"),
            // A parallel forEach's helpers are common-pool workers no woven call hands anything to,
            // so the action is what carries the run to them (#1156).
            Entry.call(Stream.class, "forEach", "streamForEach", Consumer.class),
            Entry.call(IntStream.class, "forEach", "intStreamForEach", IntConsumer.class),
            Entry.call(LongStream.class, "forEach", "longStreamForEach", LongConsumer.class),
            Entry.call(DoubleStream.class, "forEach", "doubleStreamForEach", DoubleConsumer.class),
            // The same holds for a parallel bulk operation outside the Stream API: a
            // ConcurrentHashMap.forEach given a parallelism threshold, and Arrays.parallelSetAll.
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "forEach",
                    "concurrentMapForEach", long.class, BiConsumer.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "forEachKey",
                    "concurrentMapForEachKey", long.class, Consumer.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "forEachValue",
                    "concurrentMapForEachValue", long.class, Consumer.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "forEachEntry",
                    "concurrentMapForEachEntry", long.class, Consumer.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "forEach",
                    "concurrentMapForEach", long.class, BiFunction.class, Consumer.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "forEachKey",
                    "concurrentMapForEachKey", long.class, Function.class, Consumer.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "forEachValue",
                    "concurrentMapForEachValue", long.class, Function.class, Consumer.class),
            Entry.call(java.util.concurrent.ConcurrentHashMap.class, "forEachEntry",
                    "concurrentMapForEachEntry", long.class, Function.class, Consumer.class),
            Entry.staticCall(java.util.Arrays.class, "parallelSetAll", "arraysParallelSetAll",
                    Object[].class, IntFunction.class),
            Entry.staticCall(java.util.Arrays.class, "parallelSetAll", "arraysParallelSetAll",
                    int[].class, IntUnaryOperator.class),
            Entry.staticCall(java.util.Arrays.class, "parallelSetAll", "arraysParallelSetAll",
                    long[].class, IntToLongFunction.class),
            Entry.staticCall(java.util.Arrays.class, "parallelSetAll", "arraysParallelSetAll",
                    double[].class, IntToDoubleFunction.class),
            // The rest of a Stream pipeline (#1172): a lambda given to map, filter or peek waits in
            // a slot the terminal operation lends the run to while it runs, and a terminal
            // operation's own lambdas run like forEach's action. A terminal operation not listed
            // here lends nothing, so its pipeline runs unattributed as before.
            Entry.call(Stream.class, "map", "streamMap", Function.class),
            Entry.call(Stream.class, "filter", "streamFilter", Predicate.class),
            Entry.call(Stream.class, "peek", "streamPeek", Consumer.class),
            Entry.call(Stream.class, "forEachOrdered", "streamForEachOrdered", Consumer.class),
            Entry.call(Stream.class, "collect", "streamCollect", Collector.class),
            Entry.call(Stream.class, "collect", "streamCollect", Supplier.class, BiConsumer.class,
                    BiConsumer.class),
            Entry.call(Stream.class, "reduce", "streamReduce", BinaryOperator.class),
            Entry.call(Stream.class, "reduce", "streamReduce", Object.class, BinaryOperator.class),
            Entry.call(Stream.class, "reduce", "streamReduce", Object.class, BiFunction.class,
                    BinaryOperator.class),
            Entry.call(Stream.class, "min", "streamMin", Comparator.class),
            Entry.call(Stream.class, "max", "streamMax", Comparator.class),
            Entry.call(Stream.class, "anyMatch", "streamAnyMatch", Predicate.class),
            Entry.call(Stream.class, "allMatch", "streamAllMatch", Predicate.class),
            Entry.call(Stream.class, "noneMatch", "streamNoneMatch", Predicate.class),
            Entry.call(Stream.class, "toList", "streamToList"),
            Entry.call(Stream.class, "toArray", "streamToArray"),
            Entry.call(Stream.class, "toArray", "streamToArray", IntFunction.class),
            Entry.call(Stream.class, "count", "streamCount"),
            Entry.call(Stream.class, "findFirst", "streamFindFirst"),
            Entry.call(Stream.class, "findAny", "streamFindAny"),
            // Stages that run no lambda carry the woven stages behind them, and the remaining
            // lambda stages wait in slots as map does (#1172).
            Entry.call(Stream.class, "sorted", "streamSorted"),
            Entry.call(Stream.class, "distinct", "streamDistinct"),
            Entry.call(Stream.class, "limit", "streamLimit", long.class),
            Entry.call(Stream.class, "skip", "streamSkip", long.class),
            Entry.call(Stream.class, "parallel", "streamParallel"),
            Entry.call(Stream.class, "sequential", "streamSequential"),
            Entry.call(Stream.class, "unordered", "streamUnordered"),
            Entry.call(Stream.class, "sorted", "streamSorted", Comparator.class),
            Entry.call(Stream.class, "flatMap", "streamFlatMap", Function.class),
            Entry.call(Stream.class, "takeWhile", "streamTakeWhile", Predicate.class),
            Entry.call(Stream.class, "dropWhile", "streamDropWhile", Predicate.class),
            // The last lambda stages, the stages a primitive stream inherits from BaseStream, and a
            // pipeline ended by iterator(), which lends its stages the run call by call (#1172).
            Entry.call(Stream.class, "mapMulti", "streamMapMulti", BiConsumer.class),
            Entry.call(Stream.class, "mapMultiToInt", "streamMapMultiToInt", BiConsumer.class),
            Entry.call(Stream.class, "mapMultiToLong", "streamMapMultiToLong", BiConsumer.class),
            Entry.call(Stream.class, "mapMultiToDouble", "streamMapMultiToDouble", BiConsumer.class),
            Entry.call(IntStream.class, "mapMulti", "intStreamMapMulti", IntStream.IntMapMultiConsumer.class),
            Entry.call(LongStream.class, "mapMulti", "longStreamMapMulti", LongStream.LongMapMultiConsumer.class),
            Entry.call(DoubleStream.class, "mapMulti", "doubleStreamMapMulti",
                    DoubleStream.DoubleMapMultiConsumer.class),
            Entry.call(IntStream.class, "unordered", "intStreamUnordered"),
            Entry.call(LongStream.class, "unordered", "longStreamUnordered"),
            Entry.call(DoubleStream.class, "unordered", "doubleStreamUnordered"),
            Entry.call(Stream.class, "onClose", "streamOnClose", Runnable.class),
            Entry.call(IntStream.class, "onClose", "intStreamOnClose", Runnable.class),
            Entry.call(LongStream.class, "onClose", "longStreamOnClose", Runnable.class),
            Entry.call(DoubleStream.class, "onClose", "doubleStreamOnClose", Runnable.class),
            Entry.call(Stream.class, "iterator", "streamIterator"),
            Entry.call(IntStream.class, "iterator", "intStreamIterator"),
            Entry.call(LongStream.class, "iterator", "longStreamIterator"),
            Entry.call(DoubleStream.class, "iterator", "doubleStreamIterator"),
            // spliterator() the same way, each split it hands out lent call by call (#1240).
            Entry.call(Stream.class, "spliterator", "streamSpliterator"),
            Entry.call(IntStream.class, "spliterator", "intStreamSpliterator"),
            Entry.call(LongStream.class, "spliterator", "longStreamSpliterator"),
            Entry.call(DoubleStream.class, "spliterator", "doubleStreamSpliterator"),
            Entry.call(IntStream.class, "sorted", "intStreamSorted"),
            Entry.call(IntStream.class, "distinct", "intStreamDistinct"),
            Entry.call(IntStream.class, "limit", "intStreamLimit", long.class),
            Entry.call(IntStream.class, "skip", "intStreamSkip", long.class),
            Entry.call(IntStream.class, "parallel", "intStreamParallel"),
            Entry.call(IntStream.class, "sequential", "intStreamSequential"),
            Entry.call(IntStream.class, "flatMap", "intStreamFlatMap", IntFunction.class),
            Entry.call(IntStream.class, "takeWhile", "intStreamTakeWhile", IntPredicate.class),
            Entry.call(IntStream.class, "dropWhile", "intStreamDropWhile", IntPredicate.class),
            Entry.call(IntStream.class, "mapToLong", "intStreamMapToLong", IntToLongFunction.class),
            Entry.call(IntStream.class, "mapToDouble", "intStreamMapToDouble", IntToDoubleFunction.class),
            Entry.call(IntStream.class, "asLongStream", "intStreamAsLongStream"),
            Entry.call(IntStream.class, "asDoubleStream", "intStreamAsDoubleStream"),
            Entry.call(LongStream.class, "sorted", "longStreamSorted"),
            Entry.call(LongStream.class, "distinct", "longStreamDistinct"),
            Entry.call(LongStream.class, "limit", "longStreamLimit", long.class),
            Entry.call(LongStream.class, "skip", "longStreamSkip", long.class),
            Entry.call(LongStream.class, "parallel", "longStreamParallel"),
            Entry.call(LongStream.class, "sequential", "longStreamSequential"),
            Entry.call(LongStream.class, "flatMap", "longStreamFlatMap", LongFunction.class),
            Entry.call(LongStream.class, "takeWhile", "longStreamTakeWhile", LongPredicate.class),
            Entry.call(LongStream.class, "dropWhile", "longStreamDropWhile", LongPredicate.class),
            Entry.call(LongStream.class, "mapToInt", "longStreamMapToInt", LongToIntFunction.class),
            Entry.call(LongStream.class, "mapToDouble", "longStreamMapToDouble", LongToDoubleFunction.class),
            Entry.call(LongStream.class, "asDoubleStream", "longStreamAsDoubleStream"),
            Entry.call(DoubleStream.class, "sorted", "doubleStreamSorted"),
            Entry.call(DoubleStream.class, "distinct", "doubleStreamDistinct"),
            Entry.call(DoubleStream.class, "limit", "doubleStreamLimit", long.class),
            Entry.call(DoubleStream.class, "skip", "doubleStreamSkip", long.class),
            Entry.call(DoubleStream.class, "parallel", "doubleStreamParallel"),
            Entry.call(DoubleStream.class, "sequential", "doubleStreamSequential"),
            Entry.call(DoubleStream.class, "flatMap", "doubleStreamFlatMap", DoubleFunction.class),
            Entry.call(DoubleStream.class, "takeWhile", "doubleStreamTakeWhile", DoublePredicate.class),
            Entry.call(DoubleStream.class, "dropWhile", "doubleStreamDropWhile", DoublePredicate.class),
            Entry.call(DoubleStream.class, "mapToInt", "doubleStreamMapToInt", DoubleToIntFunction.class),
            Entry.call(DoubleStream.class, "mapToLong", "doubleStreamMapToLong", DoubleToLongFunction.class),
            // The same for IntStream, LongStream and DoubleStream, and across the bridges
            // between a Stream and them: mapToInt, mapToLong, mapToDouble, mapToObj and boxed
            // keep the stages behind them in the pipeline they return (#1172).
            Entry.call(Stream.class, "mapToInt", "streamMapToInt", ToIntFunction.class),
            Entry.call(Stream.class, "mapToLong", "streamMapToLong", ToLongFunction.class),
            Entry.call(Stream.class, "mapToDouble", "streamMapToDouble", ToDoubleFunction.class),
            Entry.call(IntStream.class, "map", "intStreamMap", IntUnaryOperator.class),
            Entry.call(IntStream.class, "filter", "intStreamFilter", IntPredicate.class),
            Entry.call(IntStream.class, "peek", "intStreamPeek", IntConsumer.class),
            Entry.call(IntStream.class, "mapToObj", "intStreamMapToObj", IntFunction.class),
            Entry.call(IntStream.class, "boxed", "intStreamBoxed"),
            Entry.call(IntStream.class, "forEachOrdered", "intStreamForEachOrdered", IntConsumer.class),
            Entry.call(IntStream.class, "reduce", "intStreamReduce", int.class, IntBinaryOperator.class),
            Entry.call(IntStream.class, "reduce", "intStreamReduce", IntBinaryOperator.class),
            Entry.call(IntStream.class, "collect", "intStreamCollect", Supplier.class, ObjIntConsumer.class, BiConsumer.class),
            Entry.call(IntStream.class, "anyMatch", "intStreamAnyMatch", IntPredicate.class),
            Entry.call(IntStream.class, "allMatch", "intStreamAllMatch", IntPredicate.class),
            Entry.call(IntStream.class, "noneMatch", "intStreamNoneMatch", IntPredicate.class),
            Entry.call(IntStream.class, "sum", "intStreamSum"),
            Entry.call(IntStream.class, "count", "intStreamCount"),
            Entry.call(IntStream.class, "average", "intStreamAverage"),
            Entry.call(IntStream.class, "min", "intStreamMin"),
            Entry.call(IntStream.class, "max", "intStreamMax"),
            Entry.call(IntStream.class, "summaryStatistics", "intStreamSummaryStatistics"),
            Entry.call(IntStream.class, "toArray", "intStreamToArray"),
            Entry.call(IntStream.class, "findFirst", "intStreamFindFirst"),
            Entry.call(IntStream.class, "findAny", "intStreamFindAny"),
            Entry.call(LongStream.class, "map", "longStreamMap", LongUnaryOperator.class),
            Entry.call(LongStream.class, "filter", "longStreamFilter", LongPredicate.class),
            Entry.call(LongStream.class, "peek", "longStreamPeek", LongConsumer.class),
            Entry.call(LongStream.class, "mapToObj", "longStreamMapToObj", LongFunction.class),
            Entry.call(LongStream.class, "boxed", "longStreamBoxed"),
            Entry.call(LongStream.class, "forEachOrdered", "longStreamForEachOrdered", LongConsumer.class),
            Entry.call(LongStream.class, "reduce", "longStreamReduce", long.class, LongBinaryOperator.class),
            Entry.call(LongStream.class, "reduce", "longStreamReduce", LongBinaryOperator.class),
            Entry.call(LongStream.class, "collect", "longStreamCollect", Supplier.class, ObjLongConsumer.class, BiConsumer.class),
            Entry.call(LongStream.class, "anyMatch", "longStreamAnyMatch", LongPredicate.class),
            Entry.call(LongStream.class, "allMatch", "longStreamAllMatch", LongPredicate.class),
            Entry.call(LongStream.class, "noneMatch", "longStreamNoneMatch", LongPredicate.class),
            Entry.call(LongStream.class, "sum", "longStreamSum"),
            Entry.call(LongStream.class, "count", "longStreamCount"),
            Entry.call(LongStream.class, "average", "longStreamAverage"),
            Entry.call(LongStream.class, "min", "longStreamMin"),
            Entry.call(LongStream.class, "max", "longStreamMax"),
            Entry.call(LongStream.class, "summaryStatistics", "longStreamSummaryStatistics"),
            Entry.call(LongStream.class, "toArray", "longStreamToArray"),
            Entry.call(LongStream.class, "findFirst", "longStreamFindFirst"),
            Entry.call(LongStream.class, "findAny", "longStreamFindAny"),
            Entry.call(DoubleStream.class, "map", "doubleStreamMap", DoubleUnaryOperator.class),
            Entry.call(DoubleStream.class, "filter", "doubleStreamFilter", DoublePredicate.class),
            Entry.call(DoubleStream.class, "peek", "doubleStreamPeek", DoubleConsumer.class),
            Entry.call(DoubleStream.class, "mapToObj", "doubleStreamMapToObj", DoubleFunction.class),
            Entry.call(DoubleStream.class, "boxed", "doubleStreamBoxed"),
            Entry.call(DoubleStream.class, "forEachOrdered", "doubleStreamForEachOrdered", DoubleConsumer.class),
            Entry.call(DoubleStream.class, "reduce", "doubleStreamReduce", double.class, DoubleBinaryOperator.class),
            Entry.call(DoubleStream.class, "reduce", "doubleStreamReduce", DoubleBinaryOperator.class),
            Entry.call(DoubleStream.class, "collect", "doubleStreamCollect", Supplier.class, ObjDoubleConsumer.class, BiConsumer.class),
            Entry.call(DoubleStream.class, "anyMatch", "doubleStreamAnyMatch", DoublePredicate.class),
            Entry.call(DoubleStream.class, "allMatch", "doubleStreamAllMatch", DoublePredicate.class),
            Entry.call(DoubleStream.class, "noneMatch", "doubleStreamNoneMatch", DoublePredicate.class),
            Entry.call(DoubleStream.class, "sum", "doubleStreamSum"),
            Entry.call(DoubleStream.class, "count", "doubleStreamCount"),
            Entry.call(DoubleStream.class, "average", "doubleStreamAverage"),
            Entry.call(DoubleStream.class, "min", "doubleStreamMin"),
            Entry.call(DoubleStream.class, "max", "doubleStreamMax"),
            Entry.call(DoubleStream.class, "summaryStatistics", "doubleStreamSummaryStatistics"),
            Entry.call(DoubleStream.class, "toArray", "doubleStreamToArray"),
            Entry.call(DoubleStream.class, "findFirst", "doubleStreamFindFirst"),
            Entry.call(DoubleStream.class, "findAny", "doubleStreamFindAny"),
            // A submit whose future the caller pops can never be inspected, so the task's
            // exception reaches nobody; the POP becomes submitResultDiscarded, and a store, a
            // return or a get is left alone.
            Entry.call(ExecutorService.class, "submit", "submit", Callable.class)
                    .whenResultDiscarded("submitResultDiscarded").namingItsPlace(),
            Entry.call(ExecutorService.class, "submit", "submit", Runnable.class)
                    .whenResultDiscarded("submitResultDiscarded").namingItsPlace(),
            Entry.call(ExecutorService.class, "submit", "submit", Runnable.class, Object.class)
                    .whenResultDiscarded("submitResultDiscarded").namingItsPlace(),
            // A one-shot scheduled task is the submit shape: a popped future can never be read, so
            // the POP becomes scheduleResultDiscarded (#1281).
            Entry.call(ScheduledExecutorService.class, "schedule", "schedule",
                    Runnable.class, long.class, TimeUnit.class)
                    .whenResultDiscarded("scheduleResultDiscarded").namingItsPlace(),
            Entry.call(ScheduledExecutorService.class, "schedule", "schedule",
                    Callable.class, long.class, TimeUnit.class)
                    .whenResultDiscarded("scheduleResultDiscarded").namingItsPlace(),
            // A periodic task that throws is cancelled for good and its exception lands in a
            // future nobody reads; the hooks schedule it unchanged and hand that future to the
            // ignored-future detector (#1254).
            Entry.call(ScheduledExecutorService.class, "scheduleAtFixedRate", "scheduleAtFixedRate",
                    Runnable.class, long.class, long.class, TimeUnit.class).namingItsPlace(),
            Entry.call(ScheduledExecutorService.class, "scheduleWithFixedDelay",
                    "scheduleWithFixedDelay", Runnable.class, long.class, long.class, TimeUnit.class)
                    .namingItsPlace(),
            // The Executors factories, so a pool the run created is declared as the run's own:
            // ownership is the whole of the shutdown detector's rule, and an executor handed in
            // from outside the run is never declared (#387). Each is a static call, which the
            // static path has reached since #386, and each hook returns exactly what the factory
            // declares, so the stack after it is the stack after the call it replaces.
            Entry.staticCall(Executors.class, "newFixedThreadPool", "newFixedThreadPool", int.class),
            Entry.staticCall(Executors.class, "newFixedThreadPool", "newFixedThreadPool", int.class,
                    ThreadFactory.class),
            Entry.staticCall(Executors.class, "newCachedThreadPool", "newCachedThreadPool"),
            Entry.staticCall(Executors.class, "newCachedThreadPool", "newCachedThreadPool",
                    ThreadFactory.class),
            Entry.staticCall(Executors.class, "newSingleThreadExecutor", "newSingleThreadExecutor"),
            Entry.staticCall(Executors.class, "newSingleThreadExecutor", "newSingleThreadExecutor",
                    ThreadFactory.class),
            Entry.staticCall(Executors.class, "newScheduledThreadPool", "newScheduledThreadPool",
                    int.class),
            Entry.staticCall(Executors.class, "newScheduledThreadPool", "newScheduledThreadPool",
                    int.class, ThreadFactory.class),
            Entry.staticCall(Executors.class, "newSingleThreadScheduledExecutor",
                    "newSingleThreadScheduledExecutor"),
            Entry.staticCall(Executors.class, "newSingleThreadScheduledExecutor",
                    "newSingleThreadScheduledExecutor", ThreadFactory.class),
            Entry.staticCall(Executors.class, "newWorkStealingPool", "newWorkStealingPool"),
            Entry.staticCall(Executors.class, "newWorkStealingPool", "newWorkStealingPool", int.class),
            Entry.staticCall(Executors.class, "newVirtualThreadPerTaskExecutor",
                    "newVirtualThreadPerTaskExecutor"),
            Entry.staticCall(Executors.class, "newThreadPerTaskExecutor", "newThreadPerTaskExecutor",
                    ThreadFactory.class),
            // The unconfigurable wrappers, so a woven execute on one is decided by the executor it
            // forwards to: kotlinx's newSingleThreadContext wraps a ScheduledThreadPoolExecutor
            // this way, and its thread was never attributed to the run (#1107).
            Entry.staticCall(Executors.class, "unconfigurableExecutorService",
                    "unconfigurableExecutorService", ExecutorService.class),
            Entry.staticCall(Executors.class, "unconfigurableScheduledExecutorService",
                    "unconfigurableScheduledExecutorService", ScheduledExecutorService.class),
            // A FutureTask adapted to a Callable is run inside the JDK, out of sight of the run() row (#2299).
            Entry.staticCall(Executors.class, "callable", "executorsCallable", Runnable.class),
            Entry.staticCall(Executors.class, "callable", "executorsCallable", Runnable.class, Object.class),
            Entry.call(Exchanger.class, "exchange", "exchange", Object.class),
            Entry.call(Exchanger.class, "exchange", "exchange", Object.class, long.class,
                    TimeUnit.class),
            // A child process waited for before its output pipe is taken: the wait records which
            // pipes no thread had taken, and each getter records the take, on whichever thread
            // drains. Every hook returns what the call it replaces returns. The start rows hand
            // the detector the builder: on Linux a stderr merged into stdout is still a pipe
            // object, and only redirectErrorStream() says nothing will ever be written to it.
            Entry.call(ProcessBuilder.class, "start", "processBuilderStart"),
            Entry.staticCall(ProcessBuilder.class, "startPipeline", "processBuilderStartPipeline",
                    List.class),
            Entry.call(Process.class, "waitFor", "processWaitFor"),
            Entry.call(Process.class, "waitFor", "processWaitFor", long.class, TimeUnit.class),
            // JDK 25+. Matched by descriptor, so on an older JDK no call site carries it.
            Entry.call(Process.class, "waitFor", "processWaitFor", Duration.class),
            Entry.call(Process.class, "getInputStream", "processInputStream"),
            Entry.call(Process.class, "getErrorStream", "processErrorStream"),
            Entry.call(Process.class, "inputReader", "processInputReader"),
            Entry.call(Process.class, "inputReader", "processInputReader", Charset.class),
            Entry.call(Process.class, "errorReader", "processErrorReader"),
            Entry.call(Process.class, "errorReader", "processErrorReader", Charset.class),
            // A piped stream pair used from one thread (#994): each write is recorded against the
            // reading end its PipedOutputStream is connected to, each read against the pipe. Rows
            // on the piped types only, so a write through a variable typed OutputStream is not seen.
            Entry.call(java.io.PipedOutputStream.class, "write", "pipedWrite", int.class),
            Entry.call(java.io.PipedOutputStream.class, "write", "pipedWrite", byte[].class, int.class,
                    int.class),
            Entry.call(java.io.PipedOutputStream.class, "write", "pipedWrite", byte[].class),
            Entry.call(java.io.PipedInputStream.class, "read", "pipedRead"),
            Entry.call(java.io.PipedInputStream.class, "read", "pipedRead", byte[].class, int.class,
                    int.class),
            Entry.call(java.io.PipedInputStream.class, "read", "pipedRead", byte[].class),
            // Thread-locals used from pooled tasks (#995): each get and set inside a handed task is
            // recorded with the task, so a value an earlier task left behind is told from the
            // task's own, and a remove clears it. A subclass's own overrides still run.
            Entry.call(ThreadLocal.class, "get", "threadLocalGet"),
            Entry.call(ThreadLocal.class, "set", "threadLocalSet", Object.class).namingItsPlace(),
            Entry.call(ThreadLocal.class, "remove", "threadLocalRemove")));
}
