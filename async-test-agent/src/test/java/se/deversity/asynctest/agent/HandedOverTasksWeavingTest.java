package se.deversity.asynctest.agent;

import com.example.agentfixture.HandedOverBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.AtomicityValidator;
import se.deversity.asynctest.telemetry.TelemetryBridge;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RunnableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Work handed over through {@code invokeAll}, {@code invokeAny}, a one-shot {@code schedule},
 * {@code completeAsync} or an {@code ExecutorCompletionService} is the run's while it runs, and ordered as work
 * handed over with {@code submit} is (#2290): judged end to end, weaver, hooks, model and {@code AtomicityValidator}.
 *
 * <p>Own class, because {@code selfAttach} is at most once per JVM and this one needs
 * {@code fields=true} and {@code collections=true}; {@code forkEvery=1} gives it its own JVM.
 */
@Tag("e2e")
class HandedOverTasksWeavingTest {

    @BeforeAll
    static void attachWithFieldAndCollectionWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true,collections=true");
    }

    @AfterEach
    void stopRegistry() {
        TelemetryRegistry.stop();
    }

    /** A fixture call that may throw. */
    interface Call {
        int run() throws Exception;
    }

    /** Runs {@code call} on one worker of a fresh bridge, the way the runner feeds a round. */
    static List<String> onAWorker(Call call) throws InterruptedException {
        return onWorkers(call);
    }

    /** Runs each of {@code calls} on a worker of its own, all in one round of a fresh bridge. */
    static List<String> onWorkers(Call... calls) throws InterruptedException {
        return onWorkers("Box.value", calls);
    }

    /** The same, answering what is found of {@code field}. */
    static List<String> onWorkers(String field, Call... calls) throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        Set<Long> workers = ConcurrentHashMap.newKeySet();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        try (TelemetryBridge bridge = TelemetryBridge.activateWithFilter(validator, workers::contains)) {
            List<Thread> started = new ArrayList<>();
            for (Call call : calls) {
                Thread worker = new Thread(() -> {
                    try {
                        assertTrue(call.run() > 0, "the fixture reported an unexpected answer");
                    } catch (Throwable t) { // NOPMD - reported to the test thread below
                        failed.set(t);
                    }
                }, "run-worker");
                workers.add(worker.threadId());
                started.add(worker);
            }
            started.forEach(Thread::start);
            for (Thread worker : started) {
                worker.join(TimeUnit.SECONDS.toMillis(20));
                assertFalse(worker.isAlive(), "the worker did not finish");
            }
            TelemetryRegistry.flush();
        }
        if (failed.get() != null) {
            throw new AssertionError("the worker failed, so nothing was measured", failed.get());
        }
        return validator.analyzeAtomicity().unsafeFieldAccesses.stream()
                .filter(finding -> finding.contains(field)).toList();
    }

    /** A fixture call on a pool of its own. */
    private interface PoolCall {
        int run(ScheduledExecutorService pool) throws Exception;
    }

    private static List<String> onAPool(PoolCall call) throws InterruptedException {
        ScheduledExecutorService pool = Executors.newScheduledThreadPool(2);
        try {
            return onAWorker(() -> call.run(pool));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("work comes after what its caller wrote before handing it over, and before what the caller does once it is done")
    void aHandOverOrdersBothSides() throws InterruptedException {
        Map<HandedOverBean.Way, List<String>> reported = new EnumMap<>(HandedOverBean.Way.class);
        for (HandedOverBean.Way how : HandedOverBean.Way.values()) {
            List<String> findings = onAPool(pool -> new HandedOverBean().updateOnBothSides(pool, how));
            if (!findings.isEmpty()) {
                reported.put(how, findings);
            }
        }
        assertEquals(Map.of(), reported, "the caller waited for each");
    }

    @Test
    @DisplayName("a race between two pieces of work is reported however they are handed over (#2290)")
    void aRaceBetweenTwoPiecesIsReported() throws InterruptedException {
        List<HandedOverBean.Way> silent = new ArrayList<>();
        for (HandedOverBean.Way how : HandedOverBean.Way.values()) {
            CyclicBarrier both = new CyclicBarrier(2);
            if (how == HandedOverBean.Way.COMPLETE_ASYNC) {
                continue; // the common pool may have one thread; the caller's side is in the test below
            }
            if (onAPool(pool -> new HandedOverBean().updateInTwoPieces(pool, how, () -> meet(both))).isEmpty()) {
                silent.add(how);
            }
        }
        assertEquals(List.of(), silent, "nothing orders the two");
    }

    @Test
    @DisplayName("a race with a task that a scheduler runs over and over is reported (#2290)")
    void aRaceWithARepeatedTaskIsReported() throws InterruptedException {
        for (HandedOverBean.Repeating how : HandedOverBean.Repeating.values()) {
            for (int from : new int[] {1, 3}) {
                CountDownLatch ran = new CountDownLatch(1);
                assertFalse(onAPool(pool -> new HandedOverBean().updateBesideARepeatedTask(pool, how, from, ran::countDown,
                        () -> await(ran))).isEmpty(), how + ", from run " + from + " on");
            }
        }
    }

    @Test
    @DisplayName("a run comes after the schedule and the run before it, and before who saw its failure or the pool's end")
    void eachRunComesAfterTheOneBefore() throws InterruptedException {
        for (HandedOverBean.Repeating how : HandedOverBean.Repeating.values()) {
            Set<Thread> threads = ConcurrentHashMap.newKeySet();
            AtomicInteger runs = new AtomicInteger();
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            assertEquals(List.of(), onAPool(pool -> new HandedOverBean().updateInEachRun(pool, how, () -> {
                threads.add(Thread.currentThread());
                return (runs.incrementAndGet() >= 100 && threads.size() == 2) || System.nanoTime() - end > 0;
            })), how.name());
            assertEquals(2, threads.size(), "both threads of the pool ran it, or this shows nothing");
            CountDownLatch ran = new CountDownLatch(3);
            assertEquals(List.of(), onAPool(pool -> new HandedOverBean().updateOnceTheRepeatingEnded(pool, how,
                    ran::countDown, () -> await(ran))), how + ", the pool ended");
        }
    }

    @Test
    @DisplayName("cancelling a task that a scheduler runs over and over does not order its runs, ended or under way")
    void aRunThatOutlivesItsCancelIsReported() throws InterruptedException {
        for (HandedOverBean.Repeating how : HandedOverBean.Repeating.values()) {
            CountDownLatch wrote = new CountDownLatch(1);
            CountDownLatch updated = new CountDownLatch(1);
            assertFalse(onAPool(pool -> new HandedOverBean().updateAfterCancellingARun(pool, how, wrote::countDown,
                    () -> await(wrote), () -> await(updated), updated::countDown)).isEmpty(), how + ": it ran on");
            assertFalse(onAPool(pool -> new HandedOverBean().updateAfterCancellingARun(pool, how, () -> { },
                    () -> awaitARun((ThreadPoolExecutor) pool), () -> { }, () -> { })).isEmpty(), how + ": no run waits for a cancel");
        }
    }

    @Test
    @DisplayName("the future of a repeated task that its pool cancelled orders its reader after the last run, no other cancel does")
    void onlyThePoolsOwnCancelComesAfterTheRuns() throws InterruptedException {
        for (HandedOverBean.Repeating how : HandedOverBean.Repeating.values()) {
            for (HandedOverBean.Stopping by : HandedOverBean.Stopping.values()) {
                for (boolean gets : new boolean[] {true, false}) {
                    CountDownLatch ran = new CountDownLatch(3);
                    assertEquals(by == HandedOverBean.Stopping.BY_SHUTTING_DOWN, onAPool(pool -> new HandedOverBean().updateOnceStopped(
                            pool, how, by, gets, ran::countDown, () -> await(ran), future -> future.cancel(false))).isEmpty(),
                            how + ", " + by + (gets ? ", get" : ", isCancelled"));
                }
            }
        }
    }

    @Test
    @DisplayName("a FutureTask of the program's own orders whoever finds it done after its run, whoever ran it (#1307)")
    void aTaskOfItsOwnOrdersItsReader() throws InterruptedException {
        List<String> reported = new ArrayList<>();
        for (HandedOverBean.Runner by : HandedOverBean.Runner.values()) {
            for (boolean gets : new boolean[] {true, false}) {
                if (!onAPool(pool -> new HandedOverBean().updateOnceItsOwnTaskIsDone(pool, by, gets)).isEmpty()) {
                    reported.add(by + (gets ? ", get" : ", isDone"));
                }
            }
        }
        assertEquals(List.of(), reported);
        CountDownLatch ran = new CountDownLatch(1);
        assertFalse(onAWorker(() -> new HandedOverBean().updateBesideASecondRun(ran::countDown, () -> await(ran))).isEmpty(),
                "a run that finds the task done does nothing, and orders nobody");
    }

    @Test
    @DisplayName("what the done() of a FutureTask does comes after nobody who found it done, what its work did before (#1307)")
    void aReaderDoesNotWaitForDone() throws InterruptedException {
        for (boolean onAThread : new boolean[] {true, false}) {
            CountDownLatch over = new CountDownLatch(1);
            assertFalse(onAWorker(() -> {
                int value = new HandedOverBean().updateOnceItsDoneMethodRuns(onAThread, true, over::countDown, () -> { });
                await(over);
                return value;
            }).isEmpty(), "done() runs beside the reader" + (onAThread ? ", on a thread" : ""));
            CountDownLatch updated = new CountDownLatch(1);
            assertEquals(List.of(), onAWorker(() -> new HandedOverBean().updateOnceItsDoneMethodRuns(onAThread, false,
                    () -> await(updated), updated::countDown)), "the work came before" + (onAThread ? ", on a thread" : ""));
            long start = System.nanoTime();
            assertEquals(List.of(), onAWorker(() -> new HandedOverBean().askInDone(onAThread, 20)));
            long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(took < 1_500, took + " ms for 20 tasks that ask themselves" + (onAThread ? ", on a thread" : ""));
        }
    }

    @Test
    @DisplayName("what the method that made a FutureTask done does after that comes after nobody who found it done (#2299)")
    void aReaderDoesNotWaitForWhatFollows() throws InterruptedException {
        List<String> wrong = new ArrayList<>();
        for (HandedOverBean.GoesOn how : HandedOverBean.GoesOn.values()) {
            for (boolean onAThread : how == HandedOverBean.GoesOn.THE_THREADS_RUN ? new boolean[] {true} : new boolean[] {true, false}) {
                CountDownLatch over = new CountDownLatch(1);
                if (onAWorker(() -> {
                    int value = new HandedOverBean().updateOnceATaskThatGoesOnIsDone(how, onAThread, true, over::countDown, () -> { });
                    await(over);
                    return value;
                }).isEmpty()) {
                    wrong.add(how + (onAThread ? ", on a thread" : "") + ": the rest ran beside the reader, and nobody said so");
                }
                CountDownLatch updated = new CountDownLatch(1);
                List<String> findings = onAWorker(() -> new HandedOverBean().updateOnceATaskThatGoesOnIsDone(how, onAThread, false,
                        () -> await(updated), updated::countDown));
                if (!findings.isEmpty()) {
                    wrong.add(how + (onAThread ? ", on a thread" : "") + ": the work came before the reader, and was reported");
                }
            }
        }
        assertEquals(List.of(), wrong);
    }

    @Test
    @DisplayName("a FutureTask that another thread settles orders its reader after that thread, which one settled already does not (#2299)")
    void aTaskThatAnotherThreadSettlesOrdersItsReader() throws InterruptedException {
        for (boolean fails : new boolean[] {false, true}) {
            assertEquals(List.of(), onAWorker(() -> new HandedOverBean().updateOnceSettled(fails, false, () -> { })),
                    "what the thread did before" + (fails ? ", setException" : ", set"));
            CountDownLatch over = new CountDownLatch(1);
            assertFalse(onAWorker(() -> {
                int value = new HandedOverBean().updateOnceSettled(fails, true, over::countDown);
                await(over);
                return value;
            }).isEmpty(), "what it did after" + (fails ? ", setException" : ", set"));
            CountDownLatch second = new CountDownLatch(1);
            assertFalse(onAWorker(() -> new HandedOverBean().updateBesideASecondSettling(fails, second::countDown, () -> await(second)))
                    .isEmpty(), "a task that was settled already" + (fails ? ", setException" : ", set"));
        }
    }

    @Test
    @DisplayName("a pool's end orders its tasks whichever name of the pool they were given to (#1266)")
    void thePoolsEndUnderAnotherName() throws InterruptedException {
        for (boolean polls : new boolean[] {true, false}) {
            assertEquals(List.of(), onAPool(pool -> new HandedOverBean().updateOnceTheOtherNameEnded(
                    Executors.unconfigurableExecutorService(pool), pool, polls)), "given to the wrapper");
            assertEquals(List.of(), onAPool(pool -> new HandedOverBean().updateOnceTheOtherNameEnded(
                    pool, Executors.unconfigurableScheduledExecutorService(pool), polls)), "given to the pool");
        }
    }

    @Test
    @DisplayName("a task that was run over and over is let go of once it is cancelled")
    void aRepeatedTaskIsLetGo() throws InterruptedException {
        ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1);
        pool.setRemoveOnCancelPolicy(true);
        CountDownLatch ran = new CountDownLatch(2);
        AtomicReference<WeakReference<Runnable>> kept = new AtomicReference<>();
        try {
            onAWorker(() -> {
                Runnable work = new Runnable() {
                    @Override
                    public void run() {
                        ran.countDown();
                    }
                };
                kept.set(new WeakReference<>(work));
                int done = new HandedOverBean().repeatForAWhile(pool, HandedOverBean.Repeating.AT_FIXED_RATE, work, () -> await(ran));
                work = null; // NOPMD NullAssignment - so that this frame does not hold it
                for (int i = 0; i < 100 && !kept.get().refersTo(null); i++) {
                    System.gc();
                    Thread.sleep(20);
                }
                return done;
            });
            assertTrue(kept.get().refersTo(null), "still held");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("work a timed invokeAll gave up on is not ordered before its caller")
    void workGivenUpOnIsReported() throws InterruptedException {
        AtomicBoolean begun = new AtomicBoolean();
        CountDownLatch gaveUp = new CountDownLatch(1);
        CountDownLatch wrote = new CountDownLatch(1);
        assertFalse(onAPool(pool -> new HandedOverBean().updateAfterGivingUp(pool, begun, gaveUp::countDown,
                () -> await(gaveUp), wrote::countDown, () -> await(wrote))).isEmpty(), "it ran on");
    }

    @Test
    @DisplayName("invokeAny orders its caller after the work whose value it returned, not after one still running")
    void theLoserOfInvokeAnyIsReported() throws InterruptedException {
        CountDownLatch won = new CountDownLatch(1);
        CountDownLatch wrote = new CountDownLatch(1);
        CyclicBarrier both = new CyclicBarrier(2);
        assertFalse(onAPool(pool -> new HandedOverBean().updateBesideTheLoser(pool, () -> meet(both), won::countDown,
                () -> await(won), wrote::countDown, () -> await(wrote))).isEmpty(), "it ran on");
    }

    @Test
    @DisplayName("whoever takes a future from a completion service comes after its work, before it asks for the value")
    void takingAFutureOrders() throws InterruptedException {
        for (HandedOverBean.Taking how : HandedOverBean.Taking.values()) {
            assertEquals(List.of(), onAPool(pool -> new HandedOverBean().updateOnceTaken(pool, how)), how.name());
        }
    }

    @Test
    @DisplayName("a future taken from a queue that no completion service fills orders nothing, though its work has ended")
    void takingAFutureFromAnotherQueueOrdersNothing() throws InterruptedException {
        assertFalse(onAPool(pool -> new HandedOverBean().updateOnceTakenFromAQueueOfItsOwn(pool, future -> {
            while (!future.isDone()) {
                Thread.onSpinWait();
            }
        })).isEmpty(), "it might as well have been taken while the work ran");
    }

    @Test
    @DisplayName("a future the program put into a completion service's queue itself orders nothing, though its work has ended")
    void takingAFuturePutThereByHandOrdersNothing() throws InterruptedException {
        for (HandedOverBean.ByHand what : HandedOverBean.ByHand.values()) {
            ExecutorService one = Executors.newSingleThreadExecutor(); // so what the service collected last ended after it
            try {
                assertFalse(onAWorker(() -> new HandedOverBean().updateOnceTakenAsItWasPutThere(one, what, future -> {
                    while (!future.isDone()) {
                        Thread.onSpinWait();
                    }
                })).isEmpty(), what + " might as well have been taken while its work ran");
            } finally {
                one.shutdownNow();
            }
        }
    }

    @Test
    @DisplayName("a submitter that asks for each answer itself comes after the work, however many there are")
    void theSubmitterGetsEach() throws InterruptedException {
        // As many as a thread remembers. The table every thread shares has 4,096 places, and some of these share one.
        assertEquals(List.of(), onAPool(pool -> new HandedOverBean().updateEachOnceAnswered(pool, 1_000)));
    }

    /** Work that makes an answer, with a reference to both. */
    private static final class Making implements Callable<Object> {
        private final List<WeakReference<Object>> kept;

        Making(List<WeakReference<Object>> kept) {
            this.kept = kept;
            kept.add(new WeakReference<>(this));
        }

        @Override
        public Object call() {
            Object made = new Object();
            kept.add(new WeakReference<>(made));
            return made;
        }
    }

    @Test
    @DisplayName("what a completion service handed to another thread is not held by the one that submitted it")
    void anAnswerForAnotherIsLetGo() throws InterruptedException {
        List<WeakReference<Object>> kept = Collections.synchronizedList(new ArrayList<>());
        onAPool(pool -> {
            new HandedOverBean().answerForAnother(pool, new Making(kept));
            for (int i = 0; i < 100 && !kept.stream().allMatch(one -> one.refersTo(null)); i++) {
                System.gc();
                Thread.sleep(20);
            }
            return 1;
        });
        assertEquals(List.of(true, true), kept.stream().map(one -> one.refersTo(null)).toList(), "the work, its answer");
    }

    @Test
    @DisplayName("what nobody took from a completion service is let go of with the service, whatever runs its tasks")
    void answersNobodyTookAreLetGo() throws InterruptedException {
        for (UnaryOperator<Executor> how : List.<UnaryOperator<Executor>>of(pool -> pool, pool -> pool::execute,
                pool -> Executors.unconfigurableExecutorService((ExecutorService) pool))) {
            List<WeakReference<Object>> kept = Collections.synchronizedList(new ArrayList<>());
            AtomicReference<String> ran = new AtomicReference<>();
            onAPool(pool -> {
                Executor executor = how.apply(pool);
                ran.set(executor.getClass().getSimpleName());
                new HandedOverBean().answerForTheFirst(executor,
                        List.of(new Making(kept), new Making(kept), new Making(kept), new Making(kept)));
                for (int i = 0; i < 100 && !(kept.size() == 8 && kept.stream().allMatch(one -> one.refersTo(null))); i++) {
                    System.gc();
                    Thread.sleep(20);
                }
                return 1;
            });
            assertEquals(8, kept.size(), "four pieces of work and their answers");
            assertEquals(0, kept.stream().filter(one -> !one.refersTo(null)).count(),
                    "still held, on a " + ran);
        }
    }

    @Test
    @DisplayName("a poll of a completion service that finds nothing orders nothing")
    void anEmptyPollOrdersNothing() throws InterruptedException {
        CountDownLatch wrote = new CountDownLatch(1);
        CountDownLatch updated = new CountDownLatch(1);
        assertFalse(onAPool(pool -> new HandedOverBean().updateAfterAnEmptyPoll(pool, wrote::countDown,
                () -> await(wrote), () -> await(updated), updated::countDown)).isEmpty(), "the work still ran");
    }

    @Test
    @DisplayName("a future taken before the submit that made it has returned orders its taker as well")
    void takenBeforeTheSubmitReturned() throws InterruptedException {
        CountDownLatch taken = new CountDownLatch(1);
        // The submit starts the thread, and waits in there while the task runs and its future is taken.
        ThreadPoolExecutor one = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                task -> new Thread(task) {
                    @Override
                    public void start() {
                        super.start();
                        HandedOverTasksWeavingTest.await(taken);
                    }
                });
        try {
            assertEquals(List.of(), onAWorker(
                    () -> new HandedOverBean().updateBeforeTheSubmitReturns(one, taken::countDown)));
        } finally {
            one.shutdownNow();
        }
    }

    /** Makes a future of {@link HandedOverBean.Named} work only. */
    private static final class NamedWorkPool extends ThreadPoolExecutor {
        NamedWorkPool() {
            super(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        }

        @Override
        protected <T> RunnableFuture<T> newTaskFor(Callable<T> task) {
            assertInstanceOf(HandedOverBean.Named.class, task);
            return super.newTaskFor(task);
        }
    }

    @Test
    @DisplayName("a pool of the caller's own sees the caller's tasks, behind a wrapper of the JDK's as well")
    void aPoolBehindAWrapperSeesTheTasks() throws InterruptedException {
        ThreadPoolExecutor own = new NamedWorkPool();
        try {
            for (ExecutorService pool : List.of(own, Executors.unconfigurableExecutorService(own),
                    Executors.unconfigurableExecutorService(Executors.unconfigurableExecutorService(own)))) {
                onAWorker(() -> {
                    assertEquals(5, new HandedOverBean().sumOfNamedWork(pool));
                    return 1;
                });
            }
        } finally {
            own.shutdownNow();
        }
    }

    static void meet(CyclicBarrier both) {
        try {
            both.await(10, TimeUnit.SECONDS);
        } catch (Exception e) { // NOPMD AvoidCatchingGenericException - the fixture then fails, which fails the test
            throw new IllegalStateException(e);
        }
    }

    private static void awaitARun(ThreadPoolExecutor pool) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (pool.getCompletedTaskCount() == 0) {
            assertTrue(System.nanoTime() < deadline, "waited 10 s in vain");
            Thread.onSpinWait();
        }
    }

    /** Waits through the interrupt a cancelled task gets: it must run on. */
    static void await(CountDownLatch latch) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (latch.getCount() > 0) {
            assertTrue(System.nanoTime() < deadline, "waited 10 s in vain");
            Thread.onSpinWait();
        }
    }
}
