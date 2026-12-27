package se.deversity.asynctest;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import se.deversity.asynctest.FinishedFutures.Completion;
import se.deversity.asynctest.diagnostics.RaceConditionDetector;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the first look at a done future settles, and when (#2288 review): the answer is kept, so a growing chain
 * is walked once; it outlives the futures it was made of; and it is not taken from one the work did not finish.
 */
@Timeout(120)
class FinishedFuturesTest {

    private final RaceConditionDetector detector = new RaceConditionDetector();
    private final Box box = new Box();
    private final CountDownLatch goOn = new CountDownLatch(1);

    private static final class Box {
        int value;
    }

    @BeforeEach
    void drainWhatTheHooksPublish() {
        TelemetryRegistry.start();
    }

    @AfterEach
    void stopDraining() {
        TelemetryRegistry.stop();
    }

    private void write() {
        box.value++;
        detector.recordFieldWrite(box, "value");
    }

    /** {@return whether a read here of what {@link #write} wrote is reported as a race with it} */
    private boolean readIsReported() {
        detector.recordFieldRead(box, "value");
        return detector.analyzeRaceConditions().hasIssues();
    }

    private static <T> T onAThread(Callable<T> body) throws Exception {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                result.set(body.call());
            } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - asserted on the test thread
                failed.set(thrown);
            }
        });
        thread.start();
        thread.join();
        assertNull(failed.get(), "the thread failed");
        return result.get();
    }

    /** A task that waits for {@link #goOn}, then writes. */
    private CompletableFuture<Object> slowWrite() {
        return erased(AgentConcurrencyUtilHooks.runAsync(() -> {
            awaitGoOn();
            write();
        }));
    }

    private void awaitGoOn() {
        try {
            assertTrue(goOn.await(60, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** Waits without a hook, so the agent knows nothing of it. */
    private static void untilDone(CompletableFuture<?> future) {
        while (!future.isDone()) {
            Thread.onSpinWait();
        }
    }

    @SuppressWarnings("unchecked")
    private static CompletableFuture<Object> erased(CompletableFuture<?> future) {
        return (CompletableFuture<Object>) future;
    }

    private static CompletableFuture<Object> allOf(CompletableFuture<?>... children) {
        return erased(AgentConcurrencyUtilHooks.allOf(children));
    }

    /** {@return whether the garbage collector took the object} */
    private static boolean isCollected(WeakReference<?> reference) throws InterruptedException {
        for (int i = 0; i < 100 && !reference.refersTo(null); i++) {
            System.gc();
            Thread.sleep(20);
        }
        return reference.refersTo(null);
    }

    // ---- the answer is kept -----------------------------------------------------------------

    @Test
    @Timeout(60) // 1 s; walking the whole chain at each join took minutes
    @DisplayName("a chain that is joined at every step it grows is not walked from the start each time")
    void aGrowingChainIsWalkedOnce() {
        CompletableFuture<Object> all = CompletableFuture.completedFuture(null);
        CompletableFuture<Object> skipping = CompletableFuture.completedFuture(null);
        for (int i = 0; i < 100_000; i++) {
            all = allOf(all, CompletableFuture.completedFuture(null));
            AgentConcurrencyUtilHooks.join(all);
            skipping = AgentConcurrencyUtilHooks.exceptionally(skipping, failure -> "recovered");
            AgentConcurrencyUtilHooks.join(skipping);
        }
        assertTrue(all.isDone() && skipping.isDone());
    }

    @Test
    @Timeout(30) // 1 s; walking the whole chain at each join took minutes
    @DisplayName("nor is one that is grown inside the complete of the future it starts from")
    void aChainGrownInsideACompleteIsWalkedOnce() {
        CompletableFuture<Object> root = new CompletableFuture<>();
        AtomicReference<CompletableFuture<Object>> last = new AtomicReference<>();
        root.thenRun(() -> {
            CompletableFuture<Object> chain = root;
            for (int i = 0; i < 30_000; i++) {
                chain = AgentConcurrencyUtilHooks.copy(chain);
                AgentConcurrencyUtilHooks.join(chain);
            }
            last.set(chain);
        });
        AgentConcurrencyUtilHooks.complete(root, "v");
        assertEquals("v", AgentConcurrencyUtilHooks.join(last.get()));
    }

    @Test
    @DisplayName("what is found inside a complete of the first future still comes after everything behind the others")
    void aChainGrownInsideACompleteLosesNothing() throws Exception {
        CompletableFuture<Object> root = new CompletableFuture<>();
        CompletableFuture<Object> written = erased(AgentConcurrencyUtilHooks.runAsync(this::write));
        untilDone(written);
        AtomicReference<CompletableFuture<Object>> last = new AtomicReference<>();
        AtomicBoolean reported = new AtomicBoolean(true);
        root.thenRun(() -> {
            CompletableFuture<Object> chain = AgentConcurrencyUtilHooks.copy(allOf(root, written));
            for (int i = 0; i < 3; i++) {
                AtomicReference<CompletableFuture<Object>> joined = new AtomicReference<>(chain);
                try {
                    onAThread(() -> AgentConcurrencyUtilHooks.join(joined.get())); // settles what it can
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                chain = AgentConcurrencyUtilHooks.copy(chain);
            }
            last.set(chain);
        });
        onAThread(() -> AgentConcurrencyUtilHooks.complete(root, "v"));
        onAThread(() -> {
            AgentConcurrencyUtilHooks.join(last.get());
            reported.set(readIsReported());
            return null;
        });
        assertFalse(reported.get());
    }

    @Test
    @Timeout(60) // 1 s; a chain of 30,000 walked at each step took minutes
    @DisplayName("nor is a chain of minimal stages, which refuse to say whether they are done")
    void aGrowingChainOfMinimalStagesIsWalkedOnce() {
        CompletionStage<Object> chain = CompletableFuture.failedStage(new IllegalStateException("mine"));
        for (int i = 0; i < 30_000; i++) {
            chain = AgentConcurrencyUtilHooks.thenApply(chain, value -> value);
            AgentConcurrencyUtilHooks.handle(chain, (value, failure) -> value);
        }
        assertTrue(chain.toCompletableFuture().isCompletedExceptionally());
    }

    @Test
    @DisplayName("threads that find a future done at the same moment are all ordered after its work")
    void readersAtTheSameMomentAreAllOrdered() throws Exception {
        List<Thread> readers = new ArrayList<>();
        int rounds = 4_000;
        AtomicReferenceArray<CompletableFuture<Object>> futures = new AtomicReferenceArray<>(rounds);
        Box[] boxes = new Box[rounds];
        AtomicInteger readable = new AtomicInteger();
        CountDownLatch ended = new CountDownLatch(4);
        for (int i = 0; i < 4; i++) {
            Thread reader = new Thread(() -> {
                for (int round = 0; round < rounds; round++) {
                    CompletableFuture<Object> made;
                    while ((made = futures.get(round)) == null) {
                        Thread.onSpinWait();
                    }
                    while (!AgentConcurrencyUtilHooks.isDone(made)) {
                        Thread.onSpinWait();
                    }
                    detector.recordFieldRead(boxes[round], "value");
                    readable.incrementAndGet();
                }
                ended.countDown();
            });
            reader.setDaemon(true);
            reader.start();
            readers.add(reader);
        }
        for (int i = 0; i < rounds; i++) {
            int round = i;
            boxes[round] = new Box();
            CompletableFuture<Object> work = erased(AgentConcurrencyUtilHooks.runAsync(() -> {
                boxes[round].value++;
                detector.recordFieldWrite(boxes[round], "value");
            }));
            futures.set(round, AgentConcurrencyUtilHooks.copy(allOf(AgentConcurrencyUtilHooks.copy(work))));
            while (readable.get() < 4 * (round + 1) && readers.stream().allMatch(Thread::isAlive)) {
                Thread.onSpinWait();
            }
        }
        assertTrue(ended.await(60, TimeUnit.SECONDS));
        assertFalse(detector.analyzeRaceConditions().hasIssues(), "each found the task's own copy done");
    }

    @Test
    @DisplayName("a stage whose function has started keeps nothing of the stage before it")
    void aStageLetsGoOfItsSource() throws Exception {
        CompletableFuture<Object> source = new CompletableFuture<>();
        CompletableFuture<Object> stage = AgentConcurrencyUtilHooks.thenApply(source, value -> value);
        AgentConcurrencyUtilHooks.complete(source, "v");
        WeakReference<Object> collected = new WeakReference<>(source);
        source = null;

        assertTrue(isCollected(collected), "held by what the agent remembers");
        assertEquals("v", stage.join());
    }

    @Test
    @DisplayName("a skipped stage keeps what a complete released to its source, which nobody else holds")
    void aSkippedStageKeepsItsSourcesRelease() throws Exception {
        CompletableFuture<Object> source = new CompletableFuture<>();
        CompletableFuture<Object> skipped = AgentConcurrencyUtilHooks.exceptionally(source, failure -> "recovered");
        AtomicReference<CompletableFuture<Object>> handedOver = new AtomicReference<>(source);
        source = null;
        onAThread(() -> {
            write();
            return AgentConcurrencyUtilHooks.complete(handedOver.getAndSet(null), "v");
        });
        for (int i = 0; i < 5; i++) {
            System.gc();
            Thread.sleep(20);
        }

        assertEquals("v", AgentConcurrencyUtilHooks.join(skipped));
        assertFalse(readIsReported(), "the join returned what the completing thread put there");
    }

    // ---- not taken from work that did not finish it -----------------------------------------

    @Test
    @DisplayName("an allOf that timed out with one of two done orders nobody after the other, however late it is read")
    void anAllOfThatTimedOutOnOneOfTwo() throws Exception {
        CompletableFuture<Object> slow = slowWrite();
        CompletableFuture<Object> all = allOf(CompletableFuture.completedFuture("v"), slow);
        AgentConcurrencyUtilHooks.join(AgentConcurrencyUtilHooks.completeOnTimeout(all, null, 1, TimeUnit.MILLISECONDS));
        goOn.countDown();
        untilDone(slow);

        AgentConcurrencyUtilHooks.join(all);
        assertTrue(readIsReported(), "nothing the program did waits for the write");
    }

    @Test
    @DisplayName("a woven completeOnTimeout leaves a future with as many dependents as the JDK's")
    void aTimeoutAddsNoDependentOfTheAgents() {
        CompletableFuture<Object> source = new CompletableFuture<>();
        CompletableFuture<Object> plain = CompletableFuture.allOf(source).thenApply(nothing -> nothing);
        CompletableFuture<Object> woven = allOf(source);
        plain.completeOnTimeout(null, 1, TimeUnit.HOURS);
        AgentConcurrencyUtilHooks.completeOnTimeout(woven, null, 1, TimeUnit.HOURS);

        assertEquals(plain.getNumberOfDependents(), woven.getNumberOfDependents());
        source.complete(null);
    }

    /** Puts another future where the table keeps what is known of {@code future}. */
    private static void takeTheSlotOf(Object future) {
        Object other = new Object();
        while (((System.identityHashCode(other) ^ System.identityHashCode(future)) & 4095) != 0) {
            other = new Object();
        }
        FinishedFutures.remember(other, new FinishedFutures.Outcome(false));
    }

    @Test
    @DisplayName("a complete by the thread that made the allOf counts, whoever took its place in the table")
    void aCompleteByTheMakerIsKnownWithoutTheTable() throws Exception {
        CompletableFuture<Object> slow = slowWrite();
        CompletableFuture<Object> all = allOf(slow);
        takeTheSlotOf(all);
        assertTrue(AgentConcurrencyUtilHooks.complete(all, null));
        goOn.countDown();
        untilDone(slow);

        AgentConcurrencyUtilHooks.join(all);
        assertTrue(readIsReported(), "the complete made it done, while the task still ran");
    }

    @Test
    @DisplayName("a stage behind a cancelled allOf says nothing of the task once the allOf is gone")
    void aCancelIsRememberedWithoutItsFuture() throws Exception {
        AtomicReference<WeakReference<Object>> cancelled = new AtomicReference<>();
        CompletableFuture<Object> slow = slowWrite();
        CompletableFuture<Object> stage = onAThread(() -> {
            CompletableFuture<Object> all = allOf(slow);
            CompletableFuture<Object> behind = erased(AgentConcurrencyUtilHooks.thenRun(all, () -> { }));
            assertTrue(AgentConcurrencyUtilHooks.cancel(all, false));
            cancelled.set(new WeakReference<>(all));
            return behind;
        });
        goOn.countDown();
        untilDone(slow);
        assertTrue(isCollected(cancelled.get()), "nothing holds the allOf any more");

        AgentConcurrencyUtilHooks.isDone(stage);
        assertTrue(readIsReported(), "the cancel made the allOf done, while the task still ran");
    }

    /** A future that answers {@code isDone} itself, as a class of the code under test may. */
    private static final class Answering extends CompletableFuture<Object> {
        @Override
        public boolean isDone() {
            return super.isDone();
        }

        @Override
        public <U> CompletableFuture<U> newIncompleteFuture() {
            @SuppressWarnings("unchecked")
            CompletableFuture<U> another = (CompletableFuture<U>) new Answering();
            return another;
        }
    }

    @Test
    @DisplayName("a get that threw a CancellationException comes after no work, whatever the class")
    void aCancellationThatWasThrownIsBelieved() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch ended = new CountDownLatch(1);
        CompletableFuture<Object> source = new Answering();
        CompletableFuture<Object> stage = AgentConcurrencyUtilHooks.thenApplyAsync(source, value -> {
            running.countDown();
            awaitGoOn();
            write();
            ended.countDown();
            return value;
        });
        AgentConcurrencyUtilHooks.complete(source, "v");
        assertTrue(running.await(60, TimeUnit.SECONDS));
        assertTrue(stage.cancel(false));
        goOn.countDown();
        assertTrue(ended.await(60, TimeUnit.SECONDS));
        Thread.sleep(50); // the wrapper around the function ends too

        org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.CancellationException.class,
                () -> AgentConcurrencyUtilHooks.join(stage));
        assertTrue(readIsReported(), "the function ran on after the cancel");
    }

    // ---- a completion still under way (second review of #2288) ---------------------------------

    /** Runs what it was given when a {@code complete} on it begins, and only then completes. */
    private static final class Contended extends CompletableFuture<Object> {
        private final AtomicReference<Callable<?>> first = new AtomicReference<>();

        @Override
        public boolean complete(Object value) {
            Callable<?> before = first.getAndSet(null);
            if (before != null) {
                try {
                    before.call();
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            }
            return super.complete(value);
        }
    }

    @Test
    @DisplayName("a look while a complete is being refused leaves no order after the thread that was refused")
    void aRefusedCompletionIsNotKept() throws Exception {
        Contended contended = new Contended();
        CompletableFuture<Object> copy = AgentConcurrencyUtilHooks.copy(contended);
        contended.first.set(() -> onAThread(() -> {
            assertTrue(AgentConcurrencyUtilHooks.complete(contended, "first"));
            return onAThread(() -> AgentConcurrencyUtilHooks.isDone(copy));
        }));
        onAThread(() -> {
            write();
            assertFalse(AgentConcurrencyUtilHooks.complete(contended, "second"));
            return null;
        });

        assertEquals("first", AgentConcurrencyUtilHooks.join(copy));
        assertTrue(readIsReported(), "the other thread's complete made it done");
    }

    @Test
    @DisplayName("nor when the agent did not see who completed the future instead")
    void aRefusedCompletionIsNotKeptWhoeverWasFirst() throws Exception {
        Contended contended = new Contended();
        CompletableFuture<Object> copy = AgentConcurrencyUtilHooks.copy(contended);
        contended.first.set(() -> onAThread(() -> {
            assertTrue(contended.complete("first")); // from code that is not woven
            // Between the hook's release and its withdrawal: ordered after the caller, as far as can be told by now.
            return onAThread(() -> AgentConcurrencyUtilHooks.isDone(copy));
        }));
        onAThread(() -> {
            write();
            assertFalse(AgentConcurrencyUtilHooks.complete(contended, "second"));
            return null;
        });

        assertEquals("first", AgentConcurrencyUtilHooks.join(copy));
        assertTrue(readIsReported(), "the refused complete made nothing done");
    }

    @Test
    @DisplayName("a refused complete with the very value the work returned does not hide who completed the future")
    void aRefusedCompletionWithTheSameValue() throws Exception {
        Object shared = List.of(); // one object for everybody
        CompletableFuture<Object> task = erased(AgentConcurrencyUtilHooks.supplyAsync(() -> {
            awaitGoOn();
            write();
            return shared;
        }));
        Completion refused = Completion.of(task, shared); // began while the task ran
        goOn.countDown();
        untilDone(task);
        boolean reported = onAThread(() -> {
            AgentConcurrencyUtilHooks.join(task); // as a function would that ran inside the call
            return readIsReported();
        });
        refused.returned(false);
        assertFalse(reported, "the task made it done");
    }

    @Test
    @DisplayName("nor one whose complete was over before anybody asked about the future")
    void aRefusedCompletionWithTheSameValueOnAFutureNobodyKnew() throws Exception {
        Object shared = List.of();
        CompletableFuture<Object> made = new CompletableFuture<>();
        Completion refused = Completion.of(made, shared);
        onAThread(() -> {
            write();
            assertTrue(AgentConcurrencyUtilHooks.complete(made, shared));
            return null;
        });
        boolean reported = onAThread(() -> {
            AgentConcurrencyUtilHooks.join(AgentConcurrencyUtilHooks.copy(made));
            return readIsReported();
        });
        refused.returned(false);
        assertFalse(reported, "the other thread's complete made it done");
    }

    @Test
    @DisplayName("nor on a future that only passes that value on")
    void aRefusedCompletionWithTheSameValueFurtherOn() throws Exception {
        for (int how = 0; how < 3; how++) {
            RaceConditionDetector races = new RaceConditionDetector(); // of its own: the futures are not ordered
            Object mine = new Object();
            Object shared = List.of();
            CountDownLatch mayRun = new CountDownLatch(1);
            CompletableFuture<Object> task = erased(AgentConcurrencyUtilHooks.supplyAsync(() -> {
                try {
                    mayRun.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                races.recordFieldWrite(mine, "value");
                return shared;
            }));
            CompletableFuture<Object> passing = switch (how) {
                case 0 -> AgentConcurrencyUtilHooks.copy(task);
                case 1 -> AgentConcurrencyUtilHooks.anyOf(new CompletableFuture<?>[] {task});
                default -> AgentConcurrencyUtilHooks.exceptionally(task, failure -> "recovered");
            };
            Completion refused = Completion.of(passing, shared);
            mayRun.countDown();
            untilDone(passing);
            boolean reported = onAThread(() -> {
                AgentConcurrencyUtilHooks.join(passing);
                races.recordFieldRead(mine, "value");
                return races.analyzeRaceConditions().hasIssues();
            });
            refused.returned(false);
            assertFalse(reported, "the task made it done, " + how);
        }
    }

    @Test
    @DisplayName("a complete or a cancel that was refused found the future done, and comes after what made it so")
    void aRefusedCallerComesAfterTheWork() throws Exception {
        for (int how = 0; how < 3; how++) {
            RaceConditionDetector races = new RaceConditionDetector(); // of its own: the calls are not ordered
            Object box = new Object();
            CompletableFuture<Object> task = erased(
                    AgentConcurrencyUtilHooks.runAsync(() -> races.recordFieldWrite(box, "value")));
            untilDone(task);
            int asked = how;
            assertFalse(onAThread(() -> {
                assertFalse(switch (asked) {
                    case 0 -> AgentConcurrencyUtilHooks.complete(task, "late");
                    case 1 -> AgentConcurrencyUtilHooks.completeExceptionally(task, new IllegalStateException());
                    default -> AgentConcurrencyUtilHooks.cancel(task, true);
                });
                races.recordFieldRead(box, "value");
                return races.analyzeRaceConditions().hasIssues();
            }), "call " + how);
        }
    }

    @Test
    @DisplayName("whoever takes a future out of a queue comes after the thread that put it there, not after the one that made it done (#2298)")
    void whoeverTakesAFutureHasNotFoundItDone() throws Exception {
        List<Consumer<CompletableFuture<Object>>> ends = List.of(future -> AgentConcurrencyUtilHooks.complete(future, "v"),
                future -> AgentConcurrencyUtilHooks.completeExceptionally(future, new IllegalStateException("over")),
                future -> AgentConcurrencyUtilHooks.cancel(future, false));
        for (int i = 0; i < ends.size(); i++) {
            Consumer<CompletableFuture<Object>> end = ends.get(i);
            for (boolean asks : List.of(false, true)) {
                RaceConditionDetector races = new RaceConditionDetector();
                Box before = new Box();
                Box ofTheOneThatEndsIt = new Box();
                BlockingQueue<Object> queue = new LinkedBlockingQueue<>();
                CompletableFuture<Object> future = new CompletableFuture<>();
                onAThread(() -> {
                    races.recordFieldWrite(before, "before");
                    AgentConcurrencyUtilHooks.put(queue, future);
                    return null;
                });
                onAThread(() -> {
                    races.recordFieldWrite(ofTheOneThatEndsIt, "atItsEnd");
                    end.accept(future);
                    return null;
                });
                onAThread(() -> {
                    assertSame(future, AgentConcurrencyUtilHooks.take(queue));
                    if (asks) {
                        assertTrue(AgentConcurrencyUtilHooks.isDone(future));
                    }
                    races.recordFieldRead(before, "before");
                    races.recordFieldRead(ofTheOneThatEndsIt, "atItsEnd");
                    return null;
                });
                String report = races.analyzeRaceConditions().toString();
                assertFalse(report.contains(".before: "), report);
                assertEquals(!asks, report.contains(".atItsEnd: "), "way " + i + ", asks: " + asks + ", " + report);
            }
        }
    }

    @Test
    @DisplayName("an answer is kept while a complete of some other future is under way")
    void aCompleteOfAnotherFutureDelaysNothing() {
        CompletableFuture<Object> child = CompletableFuture.completedFuture(null);
        CompletableFuture<Object> parent = allOf(child);
        CompletableFuture<Object> other = new CompletableFuture<>();
        while (FinishedFutures.placeOf(other) != FinishedFutures.placeOf(parent)
                && FinishedFutures.placeOf(other) != FinishedFutures.placeOf(child)) {
            other = new CompletableFuture<>();
        }
        Completion underWay = Completion.of(other, "v");
        AgentConcurrencyUtilHooks.join(parent);
        assertEquals(List.of(), FinishedFutures.of(parent).follows(), "else a chain grown now is walked at every join");
        underWay.returned(false);
    }

    /**
     * A stage behind a done task waits for a busy executor, and a thread that knows nothing of the task completes it
     * by hand. {@code registers} adds what depends on the stage and is given the read.
     */
    private boolean reportedBehindAStageCompletedByHand(BiConsumer<CompletableFuture<Object>, Runnable> registers)
            throws Exception {
        ExecutorService busy = Executors.newSingleThreadExecutor();
        try {
            busy.execute(this::awaitGoOn);
            AtomicReference<CompletableFuture<Object>> stage = new AtomicReference<>();
            AtomicBoolean reported = new AtomicBoolean();
            CountDownLatch read = new CountDownLatch(1);
            onAThread(() -> {
                CompletableFuture<Object> task = erased(AgentConcurrencyUtilHooks.runAsync(this::write));
                stage.set(AgentConcurrencyUtilHooks.thenApplyAsync(task, value -> value, busy));
                registers.accept(stage.get(), () -> {
                    reported.set(readIsReported());
                    read.countDown();
                });
                untilDone(task);
                return null;
            });
            onAThread(() -> AgentConcurrencyUtilHooks.complete(stage.get(), "by hand"));
            goOn.countDown();
            assertTrue(read.await(60, TimeUnit.SECONDS));
            return reported.get();
        } finally {
            busy.shutdownNow();
        }
    }

    @Test
    @DisplayName("a function that runs inside a complete comes after that complete, not after the work it overtook")
    void aFunctionInsideACompleteKnowsWhoCompleted() throws Exception {
        assertTrue(reportedBehindAStageCompletedByHand(
                (stage, read) -> AgentConcurrencyUtilHooks.thenRun(stage, read)), "the task did not make the stage done");
    }

    @Test
    @DisplayName("a function that runs later is not ordered by what one inside the complete found")
    void aFunctionAfterACompleteKnowsWhoCompleted() throws Exception {
        ExecutorService later = Executors.newSingleThreadExecutor();
        CountDownLatch completed = new CountDownLatch(1);
        try {
            later.execute(() -> {
                try {
                    completed.await();
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            });
            assertTrue(reportedBehindAStageCompletedByHand((stage, read) -> {
                AgentConcurrencyUtilHooks.thenRunAsync(stage, read, later);
                stage.thenRun(completed::countDown); // unwoven, and run after the one below
                AgentConcurrencyUtilHooks.thenRun(stage, () -> { });
            }), "the task did not make the stage done");
        } finally {
            later.shutdownNow();
        }
    }

    @Test
    @DisplayName("a look at a future still to be done settles nothing, whatever its class says of itself")
    void aLookTooEarlySettlesNothing() throws Exception {
        CompletableFuture<Object> source = new Answering();
        CompletableFuture<Object> stage = AgentConcurrencyUtilHooks.thenApplyAsync(source, value -> {
            awaitGoOn();
            write();
            return value;
        });
        source.complete("v");
        CompletableFuture<Object> any = AgentConcurrencyUtilHooks.anyOf(
                new CompletableFuture<?>[] {stage, CompletableFuture.completedFuture("v")});
        AgentConcurrencyUtilHooks.join(any);
        goOn.countDown();

        AgentConcurrencyUtilHooks.join(stage);
        assertFalse(readIsReported(), "the join waited for the function");
    }

    @Test
    @DisplayName("a parent keeps what a complete released to its child when nothing holds the child any more")
    void aParentOutlivesItsChild() throws Exception {
        AtomicReference<CompletableFuture<Object>> child = new AtomicReference<>(new CompletableFuture<>());
        WeakReference<Object> collected = new WeakReference<>(child.get());
        CompletableFuture<Object> all = onAThread(() -> allOf(child.get())); // that thread remembers its own, and ends
        onAThread(() -> {
            write();
            return AgentConcurrencyUtilHooks.complete(child.getAndSet(null), "v");
        });
        assertTrue(isCollected(collected), "nothing holds the child");

        AgentConcurrencyUtilHooks.join(all);
        assertFalse(readIsReported(), "the child's complete made the allOf done");
    }

    // ---- which future is meant ----------------------------------------------------------------

    @Test
    @DisplayName("a composed stage is ordered after a future whose class converts it to itself")
    void aComposedFutureThatNamesItself() throws Exception {
        CompletableFuture<Object> itself = new CompletableFuture<>() {
            @Override
            public CompletableFuture<Object> toCompletableFuture() {
                return this;
            }
        };
        CompletableFuture<Object> source = new CompletableFuture<>();
        CompletableFuture<Object> stage = AgentConcurrencyUtilHooks.thenCompose(source, value -> itself);
        AgentConcurrencyUtilHooks.complete(source, "v");
        onAThread(() -> {
            write();
            return AgentConcurrencyUtilHooks.complete(itself, "v");
        });

        assertEquals("v", AgentConcurrencyUtilHooks.join(stage));
        assertFalse(readIsReported(), "the stage waited for that complete");
    }

    @Test
    @DisplayName("a composed stage that waits for another future than the one returned is ordered after its function")
    void aComposedFutureThatNamesAnother() throws Exception {
        CompletableFuture<Object> named = CompletableFuture.completedFuture("v");
        CompletableFuture<Object> neverDone = new CompletableFuture<>() {
            @Override
            public CompletableFuture<Object> toCompletableFuture() {
                return named;
            }
        };
        CompletableFuture<Object> source = new CompletableFuture<>();
        CompletableFuture<Object> stage = AgentConcurrencyUtilHooks.thenCompose(source, value -> {
            write();
            return neverDone;
        });
        onAThread(() -> source.complete("v"));

        assertEquals("v", AgentConcurrencyUtilHooks.join(stage));
        assertFalse(readIsReported(), "the function wrote before it returned");
    }

    /** A task, a stage behind it that skips its function, and an obtrude of the task's future once both are done. */
    private boolean reportedAfterAnObtrude(Function<CompletableFuture<Object>, CompletableFuture<Object>> behind,
                                           boolean readTheObtruded) throws Exception {
        CompletableFuture<Object> task = slowWrite();
        CompletableFuture<Object> stage = behind.apply(task);
        goOn.countDown();
        untilDone(stage);
        onAThread(() -> {
            AgentConcurrencyUtilHooks.obtrudeValue(task, "other");
            return null;
        });
        AgentConcurrencyUtilHooks.join(readTheObtruded ? task : stage);
        return readIsReported();
    }

    @Test
    @DisplayName("an obtrude takes nothing from a stage that was done before it")
    void anObtrudeLeavesAFinishedStageItsOrder() throws Exception {
        assertFalse(reportedAfterAnObtrude(
                task -> AgentConcurrencyUtilHooks.exceptionally(task, failure -> "recovered"), false),
                "the stage was done by the task's own end");
    }

    @Test
    @DisplayName("each obtrude of a future is heard by whoever reads it next")
    void everyObtrudeIsHeard() throws Exception {
        CompletableFuture<Object> made = allOf(CompletableFuture.completedFuture("v"));
        for (int i = 0; i < 3; i++) {
            onAThread(() -> {
                AgentConcurrencyUtilHooks.join(made); // after the write before this one
                write();
                AgentConcurrencyUtilHooks.obtrudeValue(made, "other");
                return null;
            });
        }
        AgentConcurrencyUtilHooks.join(made);
        assertFalse(readIsReported(), "the last write came before the last obtrude");
    }

    @Test
    @DisplayName("a reader of an obtruded future comes after the obtrude alone")
    void anObtrudedFutureSaysNothingOfItsTask() throws Exception {
        assertTrue(reportedAfterAnObtrude(
                task -> AgentConcurrencyUtilHooks.exceptionally(task, failure -> "recovered"), true),
                "what the reader saw is what the other thread put there");
    }
}
