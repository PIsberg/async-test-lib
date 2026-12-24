package se.deversity.asynctest;

import java.lang.ref.WeakReference;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import se.deversity.asynctest.diagnostics.RaceConditionDetector;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    // ---- which future is meant ----------------------------------------------------------------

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
