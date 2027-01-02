package se.deversity.asynctest;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import se.deversity.asynctest.diagnostics.LockOrderValidator;
import se.deversity.asynctest.diagnostics.RaceConditionDetector;

import java.lang.ref.WeakReference;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RecursiveAction;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Whom a fork/join task orders, and whose work a thread does while it runs one, or waits for one (#2290). */
@Timeout(60)
class AgentForkJoinHooksTest {

    private static final class Box {
        int value;
    }

    private final Box box = new Box();
    private final RaceConditionDetector detector = new RaceConditionDetector();
    private final ForkJoinPool pool = new ForkJoinPool(2);

    @AfterEach
    void stop() {
        pool.shutdownNow();
    }

    private void update() {
        update("value");
    }

    /** Updates the box, as {@code field} for a test that does so several times over. */
    private void update(String field) {
        detector.recordFieldRead(box, field);
        box.value++;
        detector.recordFieldWrite(box, field);
    }

    private boolean racy() {
        return detector.analyzeRaceConditions().hasIssues();
    }

    /** A step that may throw. */
    private interface Step {
        void run() throws Exception;
    }

    /** A task whose {@code compute()} is bracketed as the agent's weaver does it. */
    private static final class Task extends RecursiveAction {
        private final transient Step body;

        Task(Step body) {
            this.body = body;
        }

        @Override
        protected void compute() {
            AgentForkJoinHooks.computeStarting(this);
            try {
                body.run();
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            } finally {
                AgentForkJoinHooks.computeEnded();
            }
        }

        /** {@return a task somebody has submitted to the pool of the calling worker, taken from its queue} */
        static @Nullable ForkJoinTask<?> takeSubmitted() {
            return pollSubmission();
        }
    }

    @SuppressWarnings("unchecked")
    private static ForkJoinTask<Object> erased(ForkJoinTask<?> task) {
        return (ForkJoinTask<Object>) task;
    }

    private static void onAThread(Step step) throws InterruptedException {
        AtomicReference<@Nullable Throwable> failed = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                step.run();
            } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - asserted on the test thread
                failed.set(thrown);
            }
        });
        thread.start();
        thread.join();
        assertNull(failed.get(), () -> "a step failed: " + failed.get());
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(30, TimeUnit.SECONDS));
    }

    /** Waits for a task as unwoven code does: nothing is ordered. */
    private static void waitUnseen(ForkJoinTask<?> task) throws InterruptedException {
        while (!task.isDone()) {
            Thread.sleep(1);
        }
    }

    /**
     * As {@link #waitUnseen(ForkJoinTask)}, for a task that only a free thread of {@code pool} can run. On JDK 21 a thread that goes
     * idle while the task is forked can miss it, and stays parked until something else wakes it (#2319).
     */
    private static void waitUnseen(ForkJoinTask<?> task, ForkJoinPool pool) throws InterruptedException {
        while (!task.isDone()) {
            pool.execute(() -> { });
            Thread.sleep(1);
        }
    }

    private interface HandOver {
        void of(ForkJoinPool pool, ForkJoinTask<Object> task);
    }

    @Test
    @DisplayName("a task comes after whoever gave it to a pool, whichever call that was")
    void aTaskComesAfterItsSubmitter() throws InterruptedException {
        List<HandOver> ways = List.of(AgentForkJoinHooks::poolSubmit, AgentForkJoinHooks::poolExecute,
                AgentForkJoinHooks::poolExternalSubmit, AgentForkJoinHooks::poolInvoke);
        for (HandOver way : ways) {
            String field = "way " + ways.indexOf(way);
            Task task = new Task(() -> update(field));
            onAThread(() -> {
                update(field);
                way.of(pool, erased(task));
            });
            waitUnseen(task);
            onAThread(() -> {
                AgentForkJoinHooks.quietlyJoin(task);
                update(field);
            });
        }
        assertFalse(racy());
    }

    private interface Hears {
        boolean of(ForkJoinTask<?> task) throws InterruptedException;
    }

    @Test
    @DisplayName("a timed wait orders whoever it told that the task is done, and nobody else")
    void aTimedWaitOrdersWhenItIsOver() throws InterruptedException {
        List<Hears> ways = List.of(
                task -> AgentForkJoinHooks.quietlyJoin(task, 10, TimeUnit.SECONDS),
                task -> AgentForkJoinHooks.quietlyJoinUninterruptibly(task, 10, TimeUnit.SECONDS),
                AgentForkJoinHooks::isCompletedNormally);
        for (Hears way : ways) {
            String field = "way " + ways.indexOf(way);
            Task task = new Task(() -> update(field));
            onAThread(() -> {
                update(field);
                AgentForkJoinHooks.poolExecute(pool, task);
            });
            waitUnseen(task);
            onAThread(() -> {
                assertTrue(way.of(task));
                update(field);
            });
        }
        assertFalse(racy());
        CountDownLatch updated = new CountDownLatch(1);
        Task task = new Task(() -> {
            update();
            await(updated);
        });
        AgentForkJoinHooks.poolExecute(pool, task);
        onAThread(() -> {
            assertFalse(AgentForkJoinHooks.quietlyJoin(task, 1, TimeUnit.MILLISECONDS));
            assertFalse(AgentForkJoinHooks.quietlyJoinUninterruptibly(task, 1, TimeUnit.MILLISECONDS));
            update();
            updated.countDown();
        });
        task.quietlyJoin();
        assertTrue(racy(), "it gave up while the task was at it");
    }

    @Test
    @DisplayName("whoever makes a task done by hand comes before whoever finds it done")
    void aHandMadeEndOrders() throws InterruptedException {
        List<Consumer<Task>> ways = List.of(AgentForkJoinHooks::quietlyComplete,
                task -> AgentForkJoinHooks.complete(erased(task), null),
                task -> AgentForkJoinHooks.completeExceptionally(task, new IllegalStateException("by hand")));
        for (Consumer<Task> way : ways) {
            String field = "way " + ways.indexOf(way);
            Task task = new Task(() -> { });
            onAThread(() -> {
                update(field);
                way.accept(task);
            });
            onAThread(() -> {
                AgentForkJoinHooks.quietlyJoin(task);
                update(field);
            });
        }
        assertFalse(racy());
    }

    @Test
    @DisplayName("a complete of a task that is done already orders nobody")
    void aLateCompleteOrdersNobody() throws InterruptedException {
        Task done = new Task(() -> { });
        AgentForkJoinHooks.poolInvoke(pool, erased(done));
        onAThread(() -> {
            update();
            AgentForkJoinHooks.quietlyComplete(done);
        });
        onAThread(() -> {
            AgentForkJoinHooks.quietlyJoin(done);
            update();
        });
        assertTrue(racy());
    }

    @Test
    @DisplayName("whoever finds a pool quiescent comes after the tasks its threads have run")
    void aQuiescentPoolOrders() throws InterruptedException {
        List<Hears> ways = List.of(task -> AgentForkJoinHooks.isQuiescent(pool),
                task -> AgentForkJoinHooks.awaitQuiescence(pool, 10, TimeUnit.SECONDS));
        for (Hears way : ways) {
            String field = "way " + ways.indexOf(way);
            Task task = new Task(() -> update(field));
            onAThread(() -> {
                update(field);
                AgentForkJoinHooks.poolExecute(pool, task);
            });
            waitUnseen(task);
            while (!pool.isQuiescent()) {
                Thread.sleep(1);
            }
            onAThread(() -> {
                assertTrue(way.of(task));
                update(field);
            });
        }
        assertFalse(racy());
    }

    @Test
    @DisplayName("whoever is told that a pool is still at work comes after nothing")
    void aBusyPoolOrdersNobody() throws InterruptedException {
        CountDownLatch end = new CountDownLatch(1);
        AgentForkJoinHooks.poolExecute(pool, new Task(() -> await(end)));
        Task task = new Task(this::update);
        AgentForkJoinHooks.poolExecute(pool, task);
        waitUnseen(task);
        onAThread(() -> {
            assertFalse(AgentForkJoinHooks.isQuiescent(pool));
            assertFalse(AgentForkJoinHooks.awaitQuiescence(pool, 1, TimeUnit.MILLISECONDS));
            update();
        });
        end.countDown();
        assertTrue(racy());
    }

    @Test
    @DisplayName("a pool's quiet says nothing of a task that a thread outside of it ran itself")
    void aTaskRunByItsCallerIsNotThePools() throws InterruptedException {
        onAThread(() -> AgentForkJoinHooks.invokeAll(new Task(this::update), new Task(() -> { })));
        assertTrue(ForkJoinPool.commonPool().awaitQuiescence(10, TimeUnit.SECONDS));
        onAThread(() -> {
            assertTrue(AgentForkJoinHooks.awaitQuiescence(ForkJoinPool.commonPool(), 10, TimeUnit.SECONDS));
            update();
        });
        assertTrue(racy());
    }

    @Test
    @DisplayName("helpQuiesce orders its caller after the tasks of the pool it is in")
    void helpQuiesceIsAboutItsOwnPool() throws InterruptedException {
        CountDownLatch elsewhere = new CountDownLatch(1);
        Task root = new Task(() -> {
            Task forked = new Task(() -> {
                update();
                elsewhere.countDown();
            });
            AgentForkJoinHooks.fork(erased(forked));
            await(elsewhere); // so another thread of the pool runs it
            waitUnseen(forked);
            AgentForkJoinHooks.helpQuiesce();
            update();
        });
        AgentForkJoinHooks.poolInvoke(pool, erased(root));
        assertFalse(racy());
    }

    @Test
    @DisplayName("a pool's stage functions and asynchronous tasks come before whoever finds it quiescent")
    void aFuturesTasksAreThePools() throws InterruptedException {
        CompletableFuture<Object> done = CompletableFuture.completedFuture("v");
        onAThread(() -> {
            waitUnseenFor(AgentConcurrencyUtilHooks.runAsync(() -> update("run"), pool));
            waitUnseenFor(AgentConcurrencyUtilHooks.thenRunAsync(done, () -> update("then"), pool));
        });
        onAThread(() -> {
            assertTrue(AgentForkJoinHooks.awaitQuiescence(pool, 10, TimeUnit.SECONDS));
            update("run");
            update("then");
        });
        if (ForkJoinPool.getCommonPoolParallelism() > 1) { // else the JDK starts a thread for each of these
            onAThread(() -> {
                waitUnseenFor(AgentConcurrencyUtilHooks.runAsync(() -> update("run in the common pool")));
                waitUnseenFor(AgentConcurrencyUtilHooks.thenRunAsync(done, () -> update("then in the common pool")));
            });
            assertTrue(ForkJoinPool.commonPool().awaitQuiescence(10, TimeUnit.SECONDS));
            onAThread(() -> {
                assertTrue(AgentForkJoinHooks.awaitQuiescence(ForkJoinPool.commonPool(), 10, TimeUnit.SECONDS));
                update("run in the common pool");
                update("then in the common pool");
            });
        }
        assertFalse(racy());
    }

    private static void waitUnseenFor(Future<?> future) throws InterruptedException {
        while (!future.isDone()) {
            Thread.sleep(1);
        }
    }

    @Test
    @DisplayName("a task taken from a queue and invoked comes after the one that put it there")
    void aPolledTaskKeepsItsForker() throws InterruptedException {
        ForkJoinPool one = new ForkJoinPool(1);
        try {
            CountDownLatch busy = new CountDownLatch(1); // or the pool's thread may take the second task first
            CountDownLatch submitted = new CountDownLatch(1);
            AtomicReference<@Nullable ForkJoinTask<?>> taken = new AtomicReference<>();
            Task root = new Task(() -> {
                busy.countDown();
                await(submitted);
                ForkJoinTask<?> polled = Task.takeSubmitted();
                AgentForkJoinHooks.polled(polled);
                taken.set(polled);
                if (polled != null) {
                    AgentForkJoinHooks.quietlyInvoke(polled);
                    update();
                }
            });
            AgentForkJoinHooks.poolExecute(one, root);
            await(busy);
            Task given = new Task(this::update);
            onAThread(() -> {
                update();
                AgentForkJoinHooks.poolExecute(one, given);
                submitted.countDown();
            });
            waitUnseen(root);
            assertSame(given, taken.get());
        } finally {
            one.shutdownNow();
        }
        assertFalse(racy());
    }

    @Test
    @DisplayName("whoever takes a task out of a queue comes after the thread that put it there, and not after its compute() (#2298)")
    void whoeverTakesATaskHasNotFoundItDone() throws InterruptedException {
        for (boolean joins : List.of(false, true)) {
            String field = joins ? "joined" : "taken";
            LinkedBlockingQueue<Object> queue = new LinkedBlockingQueue<>();
            Task task = new Task(() -> update(field));
            onAThread(() -> AgentConcurrencyUtilHooks.put(queue, task));
            onAThread(() -> AgentForkJoinHooks.invoke(erased(task)));
            onAThread(() -> {
                assertSame(task, AgentConcurrencyUtilHooks.take(queue));
                if (joins) {
                    AgentForkJoinHooks.join(erased(task));
                }
                update(field);
            });
            assertEquals(!joins, detector.analyzeRaceConditions().toString().contains("." + field + ": "), "joins: " + joins);
        }
    }

    @Test
    @DisplayName("a task that is taken back with tryUnfork and run by hand belongs to the thread that does so (#2293)")
    void aTaskTakenBackIsTheThreadsOwn() throws InterruptedException {
        ForkJoinPool one = new ForkJoinPool(1); // so that nobody takes the part meanwhile
        try {
            for (boolean racing : List.of(false, true)) {
                String field = racing ? "shared" : "own";
                Task whole = new Task(() -> {
                    update(field);
                    Task part = new Task(() -> update(field));
                    AgentForkJoinHooks.fork(erased(part));
                    assertTrue(part.tryUnfork(), "nobody else runs it");
                    part.compute();
                    update(field);
                });
                onAThread(() -> AgentForkJoinHooks.poolExecute(one, whole));
                waitUnseen(whole, one);
                onAThread(() -> {
                    if (!racing) {
                        AgentForkJoinHooks.join(erased(whole));
                    }
                    update(field);
                });
                assertEquals(racing, detector.analyzeRaceConditions().toString().contains("." + field + ": "), "races: " + racing);
            }
        } finally {
            one.shutdownNow();
        }
    }

    @Test
    @DisplayName("whoever runs a task that is still in another's queue comes after nobody")
    void aTaskStillQueuedOrdersNobody() throws InterruptedException {
        ForkJoinPool one = new ForkJoinPool(1);
        CountDownLatch busy = new CountDownLatch(1); // or the pool's thread may take the second task first
        CountDownLatch end = new CountDownLatch(1);
        try {
            one.execute(() -> {
                busy.countDown();
                try {
                    await(end);
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            });
            await(busy);
            Task given = new Task(() -> { });
            onAThread(() -> {
                update();
                AgentForkJoinHooks.poolExecute(one, given);
            });
            onAThread(() -> {
                AgentForkJoinHooks.polled(null); // an empty queue
                AgentForkJoinHooks.quietlyInvoke(given);
                update();
            });
        } finally {
            end.countDown();
            one.shutdownNow();
        }
        assertTrue(racy());
    }

    @Test
    @DisplayName("invokeAll hands back the very collection it was given")
    void invokeAllHandsBackItsTasks() {
        Collection<ForkJoinTask<?>> tasks = new ArrayList<>(List.of(new Task(this::update), new Task(() -> { })));
        assertSame(tasks, AgentForkJoinHooks.invokeAll(tasks));
        assertTrue(tasks.stream().allMatch(ForkJoinTask::isCompletedNormally));
    }

    private static AsyncTestContext aRun() {
        return new AsyncTestContext(AsyncTestConfig.builder().detectAll(false).validateLockOrder(true).build());
    }

    /** What the calling thread works for: its run, and whether nested locks count. */
    private static List<Object> workingFor() {
        List<Object> all = new ArrayList<>();
        AsyncTestContext context = AsyncTestContext.agentContext();
        all.add(context == null ? "nobody" : context);
        all.add(AsyncTestContext.currentLockOrderValidator() == null ? "no locks" : "locks");
        return all;
    }

    private static void inRun(AsyncTestContext run, Step step) throws InterruptedException {
        onAThread(() -> {
            AsyncTestContext.install(run);
            try {
                step.run();
            } finally {
                AsyncTestContext.uninstall();
            }
        });
    }

    @Test
    @DisplayName("a thread works for the run of the task's submitter while it runs the task, and for nobody before and after")
    void aTaskWorksForItsSubmittersRun() throws InterruptedException {
        AsyncTestContext run = aRun();
        List<Object> seen = new ArrayList<>();
        ForkJoinPool one = new ForkJoinPool(1);
        try {
            Task inner = new Task(() -> seen.add(workingFor()));
            Task failing = new Task(() -> {
                seen.add(workingFor());
                throw new AssertionError("on purpose");
            });
            inRun(run, () -> {
                AgentForkJoinHooks.poolExecute(one, inner);
                AgentForkJoinHooks.poolExecute(one, failing);
                failing.quietlyJoin();
            });
            one.submit(() -> seen.add(workingFor())).join();
        } finally {
            one.shutdownNow();
        }
        assertEquals(List.of(List.of(run, "locks"), List.of(run, "locks"), List.of("nobody", "no locks")), seen);
    }

    private interface Waits {
        void on(ForkJoinPool pool, ForkJoinTask<Object> other) throws Exception;
    }

    @Test
    @DisplayName("what a pool thread runs while its task waits is not the run's, unless it was handed over in it")
    void whatAWaitingTaskHelpsWithIsNotTheRuns() throws InterruptedException {
        AsyncTestContext run = aRun();
        List<Waits> ways = List.of(
                (one, other) -> AgentForkJoinHooks.join(other),
                (one, other) -> AgentForkJoinHooks.quietlyJoin(other),
                (one, other) -> AgentForkJoinHooks.quietlyJoin(other, 10, TimeUnit.SECONDS),
                (one, other) -> AgentForkJoinHooks.quietlyJoinUninterruptibly(other, 10, TimeUnit.SECONDS),
                (one, other) -> AgentForkJoinHooks.helpQuiesce(),
                (one, other) -> AgentForkJoinHooks.awaitQuiescence(one, 1, TimeUnit.MILLISECONDS),
                (one, other) -> AgentForkJoinHooks.invokeAll(new Task(() -> { }), new Task(() -> { })),
                (one, other) -> AgentConcurrencyUtilHooks.get(other),
                (one, other) -> AgentConcurrencyUtilHooks.get(other, 10, TimeUnit.SECONDS));
        for (Waits way : ways) {
            int number = ways.indexOf(way);
            List<Object> unseen = new ArrayList<>();
            List<Object> seen = new ArrayList<>();
            ForkJoinPool one = new ForkJoinPool(1);
            try {
                Task root = new Task(() -> {
                    // forked by code the agent does not weave, and run by this thread while it waits
                    ForkJoinTask<?> other = ForkJoinTask.adapt(() -> unseen.add(workingFor()));
                    if (number == 6) {
                        AgentForkJoinHooks.invokeAll(other, new Task(() -> seen.add(workingFor())));
                    } else {
                        other.fork();
                        way.on(one, erased(other));
                    }
                    other.join();
                    seen.add(workingFor());
                });
                inRun(run, () -> {
                    AgentForkJoinHooks.poolExecute(one, root);
                    root.join();
                });
            } finally {
                one.shutdownNow();
            }
            assertEquals(List.of(List.of("nobody", "no locks")), unseen, "way " + number);
            List<Object> own = List.of(run, "locks");
            assertEquals(number == 6 ? List.of(own, own) : List.of(own), seen, "way " + number);
        }
    }

    @Test
    @DisplayName("a Runnable adapted as JDK 22 does is followed from whoever forks it to whoever joins it (#2293)")
    void anInterruptibleRunnableIsFollowed() throws InterruptedException {
        if (Runtime.version().feature() < 22) {
            assertThrows(UnsupportedOperationException.class, () -> AgentForkJoinHooks.adaptInterruptible(() -> { }));
            return;
        }
        for (boolean withResult : List.of(true, false)) {
            box.value = 0;
            Runnable body = () -> update(withResult ? "result" : "none");
            ForkJoinTask<Object> task = withResult ? AgentForkJoinHooks.adaptInterruptible(body, "done")
                    : erased(AgentForkJoinHooks.adaptInterruptible(body));
            body.run(); // before the task is handed over
            ForkJoinPool pool = new ForkJoinPool(1);
            try {
                AgentForkJoinHooks.poolExecute(pool, task);
                assertEquals(withResult ? "done" : null, AgentForkJoinHooks.join(task));
            } finally {
                pool.shutdownNow();
            }
            body.run();
            assertEquals(3, box.value);
        }
        assertFalse(racy(), "the pool's thread came between two updates of this one");
        assertThrows(NullPointerException.class, () -> AgentForkJoinHooks.adaptInterruptible((Runnable) null));
    }

    @Test
    @DisplayName("nothing orders what such a task does with what its forker does meanwhile (#2293)")
    void anInterruptibleRunnableRacesWithItsForker() throws InterruptedException {
        if (Runtime.version().feature() < 22) {
            assertThrows(UnsupportedOperationException.class, () -> AgentForkJoinHooks.adaptInterruptible(() -> { }, "done"));
            return;
        }
        ForkJoinTask<?> task = AgentForkJoinHooks.adaptInterruptible(() -> update("shared"));
        ForkJoinPool pool = new ForkJoinPool(1);
        try {
            AgentForkJoinHooks.poolExecute(pool, task);
            waitUnseen(task);
            update("shared");
        } finally {
            pool.shutdownNow();
        }
        assertTrue(racy(), "whoever forked it did not wait for it");
    }

    /** A future that makes its value when it is asked for it, in whichever way. */
    private static final class Lazy extends CompletableFuture<Object> {
        @Override
        public Object join() {
            return workingFor();
        }

        @Override
        public Object get() {
            return workingFor();
        }

        @Override
        public Object get(long timeout, TimeUnit unit) {
            return workingFor();
        }
    }

    @Test
    @DisplayName("what a future of the program's own does in its get or join is the run's, on a pool thread too")
    void aGetOfTheProgramsOwnIsTheRuns() throws InterruptedException {
        AsyncTestContext run = aRun();
        List<Object> seen = new ArrayList<>();
        Task root = new Task(() -> {
            seen.add(AgentConcurrencyUtilHooks.join(new Lazy()));
            seen.add(AgentConcurrencyUtilHooks.get(new Lazy()));
            seen.add(AgentConcurrencyUtilHooks.get(new Lazy(), 1, TimeUnit.SECONDS));
        });
        inRun(run, () -> {
            AgentForkJoinHooks.poolExecute(pool, root);
            root.join();
        });
        List<Object> own = List.of(run, "locks");
        assertEquals(List.of(own, own, own), seen);
    }

    private interface Batch {
        Object on(ForkJoinPool pool, List<Callable<Object>> tasks) throws Exception;
    }

    @Test
    @DisplayName("what a pool thread runs while it waits for a batch of tasks is not the run's either")
    void whatAWaitForABatchHelpsWithIsNotTheRuns() throws InterruptedException {
        AsyncTestContext run = aRun();
        List<Batch> ways = List.of(AgentConcurrencyUtilHooks::invokeAll,
                (two, tasks) -> AgentConcurrencyUtilHooks.invokeAll(two, tasks, 1, TimeUnit.DAYS),
                (two, tasks) -> String.valueOf(AgentConcurrencyUtilHooks.invokeAny(two, List.of(tasks.get(0)))),
                (two, tasks) -> String.valueOf(AgentConcurrencyUtilHooks.invokeAny(two, List.of(tasks.get(0)), 1, TimeUnit.DAYS)));
        for (Batch way : ways) {
            // A thread that waits for the first of several may give up helping before there is anything to help with.
            ForkJoinPool two = new ForkJoinPool(ways.indexOf(way) < 2 ? 2 : 3);
            List<Object> unseen = Collections.synchronizedList(new ArrayList<>());
            List<Object> seen = new ArrayList<>();
            CountDownLatch forked = new CountDownLatch(1);
            Task root = new Task(() -> {
                Thread here = Thread.currentThread();
                way.on(two, List.of(() -> {
                    // forked by code the agent does not weave, and left to whichever thread is free
                    ForkJoinTask<?> other = ForkJoinTask.adapt(() -> unseen.add(workingFor())).fork();
                    forked.countDown();
                    waitUnseen(other, two);
                    return "forked";
                }, () -> {
                    if (Thread.currentThread() == here) {
                        await(forked);
                    }
                    return "waited";
                }));
                seen.add(workingFor());
            });
            try {
                inRun(run, () -> {
                    AgentForkJoinHooks.poolExecute(two, root);
                    root.join();
                });
            } finally {
                two.shutdownNow();
            }
            assertEquals(List.of(List.of("nobody", "no locks")), unseen, "way " + ways.indexOf(way));
            assertEquals(List.of(List.of(run, "locks")), seen, "way " + ways.indexOf(way));
        }
    }

    @Test
    @DisplayName("each task of a batch that a pool thread hands to its own pool is the run's, also those it runs while it waits")
    void aBatchIsTheRunsWhoeverRunsIt() throws InterruptedException {
        AsyncTestContext run = aRun();
        List<Batch> ways = List.of(AgentConcurrencyUtilHooks::invokeAll,
                (one, tasks) -> AgentConcurrencyUtilHooks.invokeAll(one, tasks, 1, TimeUnit.DAYS),
                (one, tasks) -> String.valueOf(AgentConcurrencyUtilHooks.invokeAny(one, tasks)),
                (one, tasks) -> String.valueOf(AgentConcurrencyUtilHooks.invokeAny(one, tasks, 1, TimeUnit.DAYS)));
        for (Batch way : ways) {
            ForkJoinPool one = new ForkJoinPool(1);
            List<Object> seen = Collections.synchronizedList(new ArrayList<>());
            Task root = new Task(() -> way.on(one, List.of(() -> seen.add(workingFor()), () -> seen.add(workingFor()))));
            try {
                inRun(run, () -> {
                    AgentForkJoinHooks.poolExecute(one, root);
                    root.join();
                });
            } finally {
                one.shutdownNow();
            }
            assertEquals(Set.of(List.of(run, "locks")), Set.copyOf(seen), "way " + ways.indexOf(way));
        }
    }

    /** A pool that does a batch itself, on the thread that hands it over. */
    private static final class Doing extends ForkJoinPool {
        @Override
        public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> tasks) {
            return tasks.stream().map(Doing::<T>doing).toList();
        }

        private static <T> Future<T> doing(Callable<T> task) {
            try {
                return CompletableFuture.completedFuture(task.call());
            } catch (Exception e) {
                return CompletableFuture.failedFuture(e);
            }
        }
    }

    @Test
    @DisplayName("a batch that the program's own pool does itself is the run's")
    void aBatchOfTheProgramsOwnIsTheRuns() throws InterruptedException {
        AsyncTestContext run = aRun();
        List<Object> seen = new ArrayList<>();
        Doing doing = new Doing();
        try {
            Task root = new Task(() -> AgentConcurrencyUtilHooks.invokeAll(doing, List.of(() -> seen.add(workingFor()))));
            inRun(run, () -> {
                AgentForkJoinHooks.poolExecute(pool, root);
                root.join();
            });
        } finally {
            doing.shutdownNow();
        }
        assertEquals(List.of(List.of(run, "locks")), seen);
    }

    /** A future that makes its value itself in one of the three ways, and leaves the others to the JDK. */
    private static List<CompletableFuture<Object>> overridingOne() {
        return List.of(new CompletableFuture<>() {
            @Override
            public Object join() {
                return "own";
            }
        }, new CompletableFuture<>() {
            @Override
            public Object get() {
                return "own";
            }
        }, new CompletableFuture<>() {
            @Override
            public Object get(long timeout, TimeUnit unit) {
                return "own";
            }
        });
    }

    @Test
    @DisplayName("each way to wait for a future is judged by itself")
    void eachWaitIsJudgedByItself() {
        List<List<Boolean>> inTheJdk = overridingOne().stream().map(future -> List.of(FinishedFutures.joinsInTheJdk(future),
                FinishedFutures.getsInTheJdk(future), FinishedFutures.getsInTimeInTheJdk(future))).toList();
        assertEquals(List.of(List.of(false, true, true), List.of(true, false, true), List.of(true, true, false)), inTheJdk);
    }

    /** A pool that hands out what is queued in it, as the agent's weaver has it say so. */
    private static final class Draining extends ForkJoinPool {
        Draining() {
            super(1);
        }

        int drainInto(Collection<ForkJoinTask<?>> tasks) {
            return drainTasksTo(collecting(tasks));
        }

        @SuppressWarnings({"unchecked", "rawtypes"}) // as the weaver passes it
        private Collection<ForkJoinTask<?>> collecting(Collection<ForkJoinTask<?>> tasks) {
            return (Collection) AgentForkJoinHooks.collecting(this, (Collection) tasks);
        }
    }

    @Test
    @DisplayName("whoever drains a pool's queue comes after the threads that put the tasks there")
    void drainedTasksAreOrdered() throws InterruptedException {
        for (Collection<ForkJoinTask<?>> into : List.<Collection<ForkJoinTask<?>>>of(new ArrayList<>(), new HashSet<>())) {
            Draining one = new Draining();
            CountDownLatch end = new CountDownLatch(1);
            CountDownLatch begun = new CountDownLatch(1);
            one.execute(() -> {
                begun.countDown();
                try {
                    await(end);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            });
            await(begun);
            List<String> fields = List.of("one of " + into.getClass(), "other of " + into.getClass());
            for (String field : fields) {
                onAThread(() -> {
                    update(field);
                    AgentForkJoinHooks.poolExecute(one, new Task(() -> { }));
                });
            }
            onAThread(() -> {
                assertEquals(2, one.drainInto(into));
                fields.forEach(this::update);
            });
            end.countDown();
            one.shutdownNow();
            assertFalse(racy());
        }
        assertEquals(0, new Draining().drainInto(new ArrayList<>(List.of(new Task(() -> { })))));
    }

    /** A collection of the program's own that can be added to, and nothing else. */
    private static final class OnlyAdded extends AbstractCollection<Object> {
        private final List<Object> added = new ArrayList<>();

        @Override
        public boolean add(Object task) {
            return added.add(task);
        }

        @Override
        public Iterator<Object> iterator() {
            throw new IllegalStateException("walked by a hook");
        }

        @Override
        public int size() {
            throw new IllegalStateException("measured by a hook");
        }
    }

    /** A pool with a way of its own to hand out what is queued in it. */
    private static class DrainsItself extends ForkJoinPool {
        @Override
        protected int drainTasksTo(Collection<? super ForkJoinTask<?>> tasks) {
            return tasks.size();
        }
    }

    /** One that inherits such a way. */
    private static final class DrainsAsItsSuperclass extends DrainsItself {
    }

    @Test
    @DisplayName("a drain asks the program's collection for nothing but to add, and leaves a pool's own drain alone")
    void aDrainOnlyAdds() {
        OnlyAdded into = new OnlyAdded();
        try (Draining one = new Draining(); DrainsItself own = new DrainsItself()) {
            Collection<Object> filled = AgentForkJoinHooks.collecting(one, into);
            assertNotNull(filled);
            Task task = new Task(() -> { });
            assertTrue(filled.add(task));
            assertEquals(List.of(task), into.added);
            assertSame(into, AgentForkJoinHooks.collecting(own, into));
            assertSame(into, AgentForkJoinHooks.collecting("no pool", into));
            assertNull(AgentForkJoinHooks.collecting(one, null));
            assertSame(into, AgentForkJoinHooks.collecting(into, DrainsAsItsSuperclass.class));
            assertNull(AgentForkJoinHooks.collecting(null, ForkJoinPool.class));
            for (Class<?> by : List.of(ForkJoinPool.class, Draining.class)) {
                Collection<Object> filledBySuper = AgentForkJoinHooks.collecting(into, by);
                assertNotNull(filledBySuper);
                assertTrue(filledBySuper.add(task));
            }
            assertEquals(List.of(task, task, task), into.added);
        }
    }

    /** {@return whether a function registered under no lock and run here takes over a lock} */
    private static boolean carriesALock(LockOrderValidator locks) {
        Object before = LockOrderValidator.stageStarting(locks, null);
        try {
            return locks.handingOver() != null;
        } finally {
            LockOrderValidator.taskEnded(before);
        }
    }

    @Test
    @DisplayName("what a pool thread runs while its task waits is not guarded by the locks that task was handed over under")
    void aWaitingTasksLocksAreItsOwn() throws InterruptedException {
        AsyncTestContext run = aRun();
        LockOrderValidator locks = run.lockOrderValidator;
        assertNotNull(locks);
        List<Boolean> guarded = new ArrayList<>();
        ForkJoinPool one = new ForkJoinPool(1);
        ReentrantLock lock = new ReentrantLock();
        try {
            Callable<Object> root = () -> {
                ForkJoinTask<?> other = ForkJoinTask.adapt(() -> guarded.add(carriesALock(locks)));
                guarded.add(carriesALock(locks));
                other.fork();
                AgentForkJoinHooks.join(erased(other));
                guarded.add(carriesALock(locks));
                return "v";
            };
            inRun(run, () -> {
                lock.lock();
                locks.recordLockAcquisition(lock);
                AgentConcurrencyUtilHooks.get(AgentConcurrencyUtilHooks.submit(one, root));
                locks.recordLockRelease(lock);
                lock.unlock();
            });
        } finally {
            one.shutdownNow();
        }
        assertEquals(List.of(true, false, true), guarded);
    }

    @Test
    @DisplayName("a task counts as the pool's that runs it, whatever it was given to")
    void aTaskEndsInThePoolThatRunsIt() throws InterruptedException {
        Executor passesOn = pool::execute; // as a library's executor does, whose own calls nobody follows
        CompletableFuture<Object> done = CompletableFuture.completedFuture("v");
        onAThread(() -> {
            waitUnseenFor(AgentConcurrencyUtilHooks.runAsync(() -> update("run"), passesOn));
            waitUnseenFor(AgentConcurrencyUtilHooks.supplyAsync(() -> {
                update("supply");
                return "v";
            }, passesOn));
            waitUnseenFor(AgentConcurrencyUtilHooks.thenRunAsync(done, () -> update("then"), passesOn));
        });
        onAThread(() -> {
            assertTrue(AgentForkJoinHooks.awaitQuiescence(pool, 10, TimeUnit.SECONDS));
            update("run");
            update("supply");
            update("then");
        });
        assertFalse(racy());
    }

    @Test
    @DisplayName("a task that never ran keeps neither its pool nor the run it was handed over in")
    void aTaskKeepsNothing() throws InterruptedException {
        List<Task> kept = new ArrayList<>();
        List<WeakReference<?>> gone = handedOverAndCancelled(kept);
        for (WeakReference<?> reference : gone) {
            for (int i = 0; i < 100 && reference.get() != null; i++) {
                System.gc();
                Thread.sleep(20);
            }
            assertNull(reference.get());
        }
        assertNotNull(kept.get(0));
    }

    private static List<WeakReference<?>> handedOverAndCancelled(List<Task> kept) throws InterruptedException {
        AsyncTestContext run = aRun();
        ForkJoinPool one = new ForkJoinPool(1);
        CountDownLatch end = new CountDownLatch(1);
        Task busy = new Task(() -> await(end));
        Task never = new Task(() -> { });
        inRun(run, () -> {
            AgentForkJoinHooks.poolExecute(one, busy);
            AgentForkJoinHooks.poolExecute(one, never);
            never.cancel(false);
        });
        end.countDown();
        one.shutdown();
        assertTrue(one.awaitTermination(10, TimeUnit.SECONDS));
        kept.add(never);
        return List.of(new WeakReference<>(one), new WeakReference<>(run));
    }
}
