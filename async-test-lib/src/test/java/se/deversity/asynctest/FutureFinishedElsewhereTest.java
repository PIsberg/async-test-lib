package se.deversity.asynctest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import se.deversity.asynctest.diagnostics.RaceConditionDetector;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

/**
 * What a future says about the work behind it when something else made it done (#2288): a cancel, a timeout or
 * a {@code complete} on an {@code allOf}, a copy or a composed stage orders nobody after work that ran on, and
 * a task that cancels its own future orders whoever sees that after what it did.
 *
 * <p>Every wait here is unwoven, so nothing but the hook under test tells the model of an order.
 */
@Timeout(60)
class FutureFinishedElsewhereTest {

    private static final class Box {
        int value;
    }

    /** Runs {@code body} on a thread of its own and hands on what it threw. */
    private static void onAThread(java.util.concurrent.Callable<?> body) throws Exception {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                body.call();
            } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - asserted on the test thread
                failed.set(thrown);
            }
        });
        thread.start();
        thread.join();
        assertNull(failed.get(), "the set-up failed");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static void untilDone(Future<?> future) {
        while (!future.isDone()) {
            Thread.onSpinWait();
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T erased(Object value) {
        return (T) value;
    }

    // ---- cancel -----------------------------------------------------------------------------

    /** How a thread learns that a future was cancelled. */
    private enum Seen { IS_DONE, GET, TIMED_GET, JOIN }

    private static void see(Future<Object> future, Seen how) throws Exception {
        try {
            switch (how) {
                case IS_DONE -> assertTrue(AgentConcurrencyUtilHooks.isDone(future));
                case GET -> AgentConcurrencyUtilHooks.get(future);
                case TIMED_GET -> AgentConcurrencyUtilHooks.get(future, 1, TimeUnit.SECONDS);
                case JOIN -> AgentConcurrencyUtilHooks.join((CompletableFuture<Object>) future);
            }
        } catch (CancellationException expected) {
            assertTrue(how != Seen.IS_DONE);
        }
    }

    /** A task that writes a box and cancels its own future, or cancels it first and writes then. */
    private static boolean selfCancelReported(boolean completable, boolean writeFirst, boolean bySubmitter, Seen how)
            throws Exception {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        AtomicReference<Future<Object>> shared = new AtomicReference<>();
        CountDownLatch known = new CountDownLatch(1);
        Runnable write = () -> {
            box.value = 1;
            detector.recordFieldWrite(box, "value");
        };
        Runnable task = () -> {
            await(known);
            if (writeFirst) {
                write.run();
            }
            assertTrue(AgentConcurrencyUtilHooks.cancel(shared.get(), false));
            if (!writeFirst) {
                write.run();
            }
        };
        java.util.concurrent.Callable<?> observe = () -> {
            see(shared.get(), how);
            detector.recordFieldRead(box, "value");
            return null;
        };
        onAThread(() -> {
            shared.set(erased(completable ? AgentConcurrencyUtilHooks.runAsync(task, pool)
                    : AgentConcurrencyUtilHooks.submit(pool, task)));
            known.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
            return bySubmitter ? observe.call() : null;
        });
        if (!bySubmitter) {
            onAThread(observe);
        }
        return detector.analyzeRaceConditions().hasIssues();
    }

    @Test
    @DisplayName("a task that cancels its own future orders whoever finds it cancelled after what it did (#2288)")
    void aTaskThatCancelsItsOwnFuturePublishes() throws Exception {
        for (boolean completable : new boolean[] {true, false}) {
            for (boolean bySubmitter : new boolean[] {true, false}) {
                for (Seen how : completable ? Seen.values() : new Seen[] {Seen.IS_DONE, Seen.GET, Seen.TIMED_GET}) {
                    String where = how + ", CompletableFuture " + completable + ", by the submitter " + bySubmitter;
                    assertFalse(selfCancelReported(completable, true, bySubmitter, how), where + ": written, then cancelled");
                    assertTrue(selfCancelReported(completable, false, bySubmitter, how), where + ": cancelled, then written");
                }
            }
        }
    }

    /** Two threads write a box and cancel a future one after the other; whoever finds it cancelled reads the second box. */
    private static boolean lateCancelReported(Future<Object> future, boolean first) throws Exception {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box won = new Box();
        Box late = new Box();
        onAThread(() -> {
            won.value = 1;
            detector.recordFieldWrite(won, "value");
            return AgentConcurrencyUtilHooks.cancel(future, false);
        });
        onAThread(() -> {
            late.value = 1;
            detector.recordFieldWrite(late, "value");
            return AgentConcurrencyUtilHooks.cancel(future, false);
        });
        onAThread(() -> {
            assertTrue(AgentConcurrencyUtilHooks.isDone(future));
            detector.recordFieldRead(first ? won : late, "value");
            return null;
        });
        return detector.analyzeRaceConditions().hasIssues();
    }

    @Test
    @DisplayName("a cancel that came too late publishes nothing, although it may answer true (#2288)")
    void aLateCancelPublishesNothing() throws Exception {
        for (List<Future<Object>> futures : List.of(
                List.<Future<Object>>of(new CompletableFuture<>(), new CompletableFuture<>()),
                List.<Future<Object>>of(new java.util.concurrent.FutureTask<>(() -> 1),
                        new java.util.concurrent.FutureTask<>(() -> 1)))) {
            assertFalse(lateCancelReported(futures.get(0), true), "the cancel that made it done");
            assertTrue(lateCancelReported(futures.get(1), false), "the one that found it cancelled");
        }
        assertTrue(lateCancelReported(CompletableFuture.completedFuture("v"), true), "refused: it had a value");
    }

    @Test
    @DisplayName("a woven cancel answers and throws as the future's own does (#2288)")
    void aWovenCancelAnswersAsTheFutureDoes() {
        CompletableFuture<Object> open = new CompletableFuture<>();
        assertTrue(AgentConcurrencyUtilHooks.cancel(open, true));
        assertTrue(open.isCancelled());
        assertTrue(AgentConcurrencyUtilHooks.cancel(open, true), "the JDK answers true for one cancelled before");
        assertFalse(AgentConcurrencyUtilHooks.cancel(CompletableFuture.completedFuture("v"), true));
        CompletableFuture<Object> refusing = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                throw new IllegalStateException("mine");
            }
        };
        assertEquals("mine", org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> AgentConcurrencyUtilHooks.cancel(refusing, true)).getMessage());
        // One of two that race to cancel a FutureTask is told false, though it finds the task cancelled.
        java.util.concurrent.FutureTask<Object> lost = new java.util.concurrent.FutureTask<>(() -> 1) {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                super.cancel(mayInterruptIfRunning);
                return super.cancel(mayInterruptIfRunning);
            }
        };
        assertFalse(AgentConcurrencyUtilHooks.cancel(lost, true), "the other thread's cancel did it");
        assertTrue(lost.isCancelled());
    }

    @Test
    @DisplayName("a cancel of a done future runs the functions still waiting on it, as the JDK's does (#2288)")
    void aLateCancelRunsWhatWaits() throws Exception {
        CompletableFuture<Object> source = new CompletableFuture<>();
        CompletableFuture<Object> waiting = source.thenApply(value -> value); // run last: the newest goes first
        AtomicReference<Boolean> ranInTheCancel = new AtomicReference<>();
        source.thenRun(() -> {
            assertFalse(AgentConcurrencyUtilHooks.cancel(source, false));
            ranInTheCancel.set(waiting.isDone());
        });
        onAThread(() -> source.complete("v"));

        assertEquals(true, ranInTheCancel.get(), "a function that waits for it here would wait for ever");
    }

    @Test
    @DisplayName("getNow asks a class of the user's nothing the program did not (#2288)")
    void getNowAsksTheUsersClassNothing() {
        Object absent = new Object();
        class ByGetNow extends CompletableFuture<Object> {
            @Override
            public boolean isDone() {
                return AgentConcurrencyUtilHooks.getNow(this, absent) != absent;
            }
        }
        ByGetNow future = new ByGetNow();
        assertFalse(future.isDone());
        future.complete("v");
        assertTrue(future.isDone());
    }

    // ---- a future made of others --------------------------------------------------------------

    /** What makes the parent done. */
    private enum Finish {
        ITS_WORK, ITS_WORK_FAILING, ITS_WORK_UNDER_OR_TIMEOUT, ITS_WORK_UNDER_COMPLETE_ON_TIMEOUT,
        ITS_WORK_THEN_A_REFUSED_COMPLETE,
        CANCEL, COMPLETE, COMPLETE_EXCEPTIONALLY, OR_TIMEOUT, COMPLETE_ON_TIMEOUT;

        boolean byItsWork() {
            return name().startsWith("ITS_WORK");
        }
    }

    /** The future made of another, and whose write is read once it is done. */
    private enum Parent { ALL_OF, ANY_OF, COPY, COMPOSED, COMPOSED_FUNCTION }

    /** How the reader learns that the parent is done. */
    private enum Reader { IS_DONE, STAGE }

    private static CompletableFuture<Object> made(Parent parent, Runnable write, Runnable childBody, ExecutorService pool,
                                                  AtomicReference<CompletableFuture<Object>> child) {
        if (parent == Parent.COMPOSED || parent == Parent.COMPOSED_FUNCTION) {
            CompletableFuture<Object> source = erased(AgentConcurrencyUtilHooks.runAsync(() -> { }, pool));
            source.join();
            return AgentConcurrencyUtilHooks.thenComposeAsync(source, value -> {
                if (parent == Parent.COMPOSED_FUNCTION) {
                    write.run();
                }
                child.set(erased(AgentConcurrencyUtilHooks.runAsync(childBody, pool)));
                return child.get();
            }, pool);
        }
        child.set(erased(AgentConcurrencyUtilHooks.runAsync(childBody, pool)));
        return switch (parent) {
            case ALL_OF -> erased(AgentConcurrencyUtilHooks.allOf(new CompletableFuture<?>[] {child.get()}));
            case ANY_OF -> AgentConcurrencyUtilHooks.anyOf(new CompletableFuture<?>[] {child.get()});
            default -> AgentConcurrencyUtilHooks.copy(child.get());
        };
    }

    private static CompletableFuture<Object> bounded(CompletableFuture<Object> parent, Finish finish) {
        return switch (finish) {
            case OR_TIMEOUT -> AgentConcurrencyUtilHooks.orTimeout(parent, 1, TimeUnit.MILLISECONDS);
            case COMPLETE_ON_TIMEOUT ->
                AgentConcurrencyUtilHooks.completeOnTimeout(parent, null, 1, TimeUnit.MILLISECONDS);
            case ITS_WORK_UNDER_OR_TIMEOUT -> AgentConcurrencyUtilHooks.orTimeout(parent, 1, TimeUnit.HOURS);
            case ITS_WORK_UNDER_COMPLETE_ON_TIMEOUT ->
                AgentConcurrencyUtilHooks.completeOnTimeout(parent, null, 1, TimeUnit.HOURS);
            default -> parent;
        };
    }

    /**
     * A task that writes a box, behind a future made of its own; the parent is made done by {@code finish}, and
     * a thread that finds it done after the task has ended all the same reads the box.
     */
    private static boolean readAfterParentReported(Parent parent, Finish finish, Reader reader) throws Exception {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch abandoned = new CountDownLatch(1);
        AtomicReference<CompletableFuture<Object>> child = new AtomicReference<>();
        Runnable write = () -> {
            box.value = 1;
            detector.recordFieldWrite(box, "value");
        };
        Runnable childBody = () -> {
            await(abandoned);
            if (parent != Parent.COMPOSED_FUNCTION) {
                write.run();
            }
            if (finish == Finish.ITS_WORK_FAILING) {
                throw new IllegalStateException("the work's own");
            }
        };
        onAThread(() -> {
            CompletableFuture<Object> made = made(parent, write, childBody, pool, child);
            while (child.get() == null) {
                Thread.onSpinWait();
            }
            TimeUnit.MILLISECONDS.sleep(parent.name().startsWith("COMPOSED") ? 20 : 0); // the function has returned
            bounded(made, finish); // only now: a stage timed out before its function started never calls it
            if (finish.byItsWork()) {
                abandoned.countDown();
                untilDone(made);
            }
            switch (finish) {
                case ITS_WORK_THEN_A_REFUSED_COMPLETE -> assertFalse(AgentConcurrencyUtilHooks.complete(made, null));
                case CANCEL -> assertTrue(AgentConcurrencyUtilHooks.cancel(made, false));
                case COMPLETE -> assertTrue(AgentConcurrencyUtilHooks.complete(made, null));
                case COMPLETE_EXCEPTIONALLY -> assertTrue(
                        AgentConcurrencyUtilHooks.completeExceptionally(made, new IllegalStateException("mine")));
                case COMPLETE_ON_TIMEOUT -> { // nothing but a look while the work runs can tell this value from its own
                    while (!AgentConcurrencyUtilHooks.isDone(made)) {
                        Thread.onSpinWait();
                    }
                }
                default -> untilDone(made);
            }
            abandoned.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
            if (reader == Reader.STAGE) {
                AgentConcurrencyUtilHooks.whenComplete(made,
                        (value, thrown) -> detector.recordFieldRead(box, "value"));
            } else {
                assertTrue(AgentConcurrencyUtilHooks.isDone(made));
                detector.recordFieldRead(box, "value");
            }
            return null;
        });
        return detector.analyzeRaceConditions().hasIssues();
    }

    @Test
    @DisplayName("a future made of others orders its reader after their work only when that work made it done (#2288)")
    void aParentFinishedElsewherePublishesNothing() throws Exception {
        List<String> wrong = new ArrayList<>();
        for (Parent parent : Parent.values()) {
            for (Finish finish : Finish.values()) {
                for (Reader reader : Reader.values()) {
                    if (readAfterParentReported(parent, finish, reader) == finish.byItsWork()) {
                        wrong.add(parent + " made done by " + finish + ", read by " + reader);
                    }
                }
            }
        }
        assertEquals(List.of(), wrong);
    }

    /** The composed stage's function writes, a timeout ends the stage, and a thread that did not register it reads. */
    @Test
    @DisplayName("a composed stage finished elsewhere says nothing of its function on another thread either (#2288)")
    void aComposedStageFinishedElsewhereSaysNothingOnAnotherThread() throws Exception {
        for (boolean byItsWork : new boolean[] {true, false}) {
            RaceConditionDetector detector = new RaceConditionDetector();
            Box box = new Box();
            CompletableFuture<Object> source = new CompletableFuture<>();
            CompletableFuture<Object> inner = new CompletableFuture<>();
            AtomicReference<CompletableFuture<Object>> stage = new AtomicReference<>();
            onAThread(() -> {
                stage.set(AgentConcurrencyUtilHooks.thenCompose(source, value -> {
                    box.value = 1;
                    detector.recordFieldWrite(box, "value");
                    return inner;
                }));
                return null;
            });
            onAThread(() -> source.complete("v")); // unwoven: runs the function, orders nothing
            onAThread(() -> byItsWork ? inner.complete("v")
                    : AgentConcurrencyUtilHooks.completeExceptionally(stage.get(), new IllegalStateException("mine")));
            onAThread(() -> {
                assertTrue(AgentConcurrencyUtilHooks.isDone(stage.get()));
                detector.recordFieldRead(box, "value");
                return null;
            });
            assertEquals(!byItsWork, detector.analyzeRaceConditions().hasIssues(), "by its work: " + byItsWork);
        }
    }

    /** Makes stages with the hooks, on a thread of its own, until {@code times} of them are in the slot of {@code future}. */
    private static List<Object> sharingTheSlotOf(Object future, int times) throws Exception {
        List<Object> sharing = new ArrayList<>();
        onAThread(() -> {
            CompletableFuture<Object> pending = new CompletableFuture<>();
            for (int i = 0; i < 1_000_000 && sharing.size() < times; i++) {
                CompletableFuture<Object> other = AgentConcurrencyUtilHooks.thenApply(pending, value -> value);
                if (((System.identityHashCode(other) ^ System.identityHashCode(future)) & 0xFFF) == 0) {
                    sharing.add(other);
                }
            }
            return null;
        });
        assertEquals(times, sharing.size(), "premise: futures whose hashes meet");
        return sharing;
    }

    private interface Meanwhile {
        void happens(Object future) throws Exception;
    }

    /** A stage's function writes a box, {@code meanwhile} happens, and a thread that did not register the stage reads. */
    private static boolean reportedAfter(Meanwhile meanwhile) throws Exception {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        CompletableFuture<Object> source = new CompletableFuture<>();
        AtomicReference<CompletableFuture<Object>> stage = new AtomicReference<>();
        TelemetryRegistry.start(); // as the agent does; nothing empties the ring of the submissions otherwise
        try {
            onAThread(() -> {
                stage.set(AgentConcurrencyUtilHooks.thenApply(source, value -> {
                    box.value = 1;
                    detector.recordFieldWrite(box, "value");
                    return value;
                }));
                return null;
            });
            onAThread(() -> source.complete("v")); // unwoven: runs the function, orders nothing
            meanwhile.happens(stage.get());
        } finally {
            TelemetryRegistry.stop();
        }
        onAThread(() -> {
            assertTrue(AgentConcurrencyUtilHooks.isDone(stage.get()));
            detector.recordFieldRead(box, "value");
            return null;
        });
        return detector.analyzeRaceConditions().hasIssues();
    }

    /** The table is of a fixed size, so the bound is part of what is promised: the docs name it. */
    @Test
    @DisplayName("a done future orders a reader on another thread until eight newer ones took its place (#2356)")
    void futuresMadeSinceHideNoWork() throws Exception {
        List<Object> held = new ArrayList<>();
        assertFalse(reportedAfter(future -> held.addAll(sharingTheSlotOf(future, FinishedFutures.KEPT_PER_SLOT - 1))));
        assertTrue(reportedAfter(future -> held.addAll(sharingTheSlotOf(future, FinishedFutures.KEPT_PER_SLOT))));
        assertEquals(2 * FinishedFutures.KEPT_PER_SLOT - 1, held.size(), "and none was collected meanwhile");
    }

    @Test
    @DisplayName("a future that is noted again takes one place (#2356)")
    void aFutureNotedAgainTakesOnePlace() throws Exception {
        List<Object> held = new ArrayList<>();
        assertFalse(reportedAfter(future -> {
            held.addAll(sharingTheSlotOf(future, 1));
            for (int i = 0; i < FinishedFutures.KEPT_PER_SLOT; i++) {
                FinishedFutures.remember(held.get(0), new FinishedFutures.Outcome(false));
            }
        }));
    }

    @Test
    @DisplayName("a future that was collected takes no place from one that was not (#2356)")
    void aCollectedFutureTakesNoPlace() throws Exception {
        List<Object> held = new ArrayList<>();
        assertFalse(reportedAfter(future -> {
            List<WeakReference<Object>> dropped = sharingTheSlotOf(future, FinishedFutures.KEPT_PER_SLOT - 1).stream()
                    .map(WeakReference::new).toList();
            for (int i = 0; i < 200 && !dropped.stream().allMatch(one -> one.refersTo(null)); i++) {
                System.gc();
                Thread.sleep(10);
            }
            assertTrue(dropped.stream().allMatch(one -> one.refersTo(null)), "premise: they were collected");
            held.addAll(sharingTheSlotOf(future, FinishedFutures.KEPT_PER_SLOT - 1));
        }));
        assertEquals(FinishedFutures.KEPT_PER_SLOT - 1, held.size());
    }

    @Test
    @DisplayName("a thenApply whose function returns a future is done when the function is (#2288)")
    void aFutureAsAValueIsNotWaitedFor() throws Exception {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        CompletableFuture<Object> pending = new CompletableFuture<>();
        Object value = AgentConcurrencyUtilHooks.join(AgentConcurrencyUtilHooks.thenApplyAsync(
                CompletableFuture.completedFuture("v"), seen -> {
                    box.value = 1;
                    detector.recordFieldWrite(box, "value");
                    return pending;
                }));
        assertEquals(pending, value);
        detector.recordFieldRead(box, "value");
        assertFalse(detector.analyzeRaceConditions().hasIssues(), "the function ran before the stage was done");
    }

    @Test
    @DisplayName("a future class of the user's is asked nothing about how it came to be done (#2288)")
    void aUsersFutureIsNotAsked() throws Exception {
        List<String> asked = new ArrayList<>();
        class Mine extends CompletableFuture<Object> {
            @Override
            public <U> CompletableFuture<U> newIncompleteFuture() {
                asked.add("newIncompleteFuture");
                return new CompletableFuture<>();
            }

            @Override
            public boolean isCompletedExceptionally() {
                asked.add("isCompletedExceptionally");
                return super.isCompletedExceptionally();
            }
        }
        Mine failed = new Mine();
        failed.completeExceptionally(new IllegalStateException("mine"));
        assertTrue(AgentConcurrencyUtilHooks.isDone(erased(failed)));
        org.junit.jupiter.api.Assertions.assertThrows(ExecutionException.class,
                () -> AgentConcurrencyUtilHooks.get(erased(failed)));
        assertEquals(List.of(), asked);
        new Mine().completeOnTimeout("late", 1, TimeUnit.HOURS);
        List<String> byTheJdk = List.copyOf(asked);
        asked.clear();
        AgentConcurrencyUtilHooks.completeOnTimeout(erased(new Mine()), "late", 1, TimeUnit.HOURS);
        assertEquals(byTheJdk, asked);
    }
}
