package se.deversity.asynctest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.RaceConditionDetector;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whom a {@code FutureTask} of the program's own orders when a hook runs it (#1307, #2290): whoever finds it done, after
 * the one run that made it so, and after nothing else.
 */
@Timeout(60)
class FutureTaskRunsTest {

    private static final class Box {
        int value;
    }

    private final Box box = new Box();
    private final RaceConditionDetector detector = new RaceConditionDetector();

    private void update(String field) {
        update(box, field);
    }

    private void update(Box shared, String field) {
        update(detector, shared, field);
    }

    private static void update(RaceConditionDetector detector, Box shared, String field) {
        detector.recordFieldRead(shared, field);
        shared.value++;
        detector.recordFieldWrite(shared, field);
    }

    private List<String> reported() {
        return reported(detector);
    }

    private static List<String> reported(RaceConditionDetector detector) {
        String report = detector.analyzeRaceConditions().toString();
        return List.of("before", "in the task", "after").stream().filter(field -> report.contains("." + field + ": ")).toList();
    }

    /** A step that may throw. */
    private interface Step {
        void run() throws Exception;
    }

    private static final class Running {
        private final AtomicReference<@Nullable Throwable> failed = new AtomicReference<>();
        private final Thread thread;

        Running(Step step) {
            thread = new Thread(() -> {
                try {
                    step.run();
                } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - asserted on the test thread
                    failed.set(thrown);
                }
            });
            thread.start();
        }

        void end() throws InterruptedException {
            thread.join();
            assertNull(failed.get(), () -> "a step failed: " + failed.get());
        }
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(30, TimeUnit.SECONDS));
    }

    /** {@link #await} where nothing may be thrown. */
    private static void awaitOrFail(CountDownLatch latch) {
        try {
            await(latch);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T erased(Object value) {
        return (T) value;
    }

    private static void run(FutureTask<?> task) {
        AgentConcurrencyUtilHooks.futureTaskRun(erased(task));
    }

    @Test
    @DisplayName("a task may ask for its own value once it is done")
    void aTaskThatAsksItselfIsNotKeptWaiting() throws InterruptedException {
        long start = System.nanoTime();
        for (int i = 0; i < 20; i++) {
            FutureTask<Integer> task = new FutureTask<>(() -> 1) {
                @Override
                protected void done() {
                    try {
                        assertEquals(1, AgentConcurrencyUtilHooks.get(erased(this)));
                        assertTrue(AgentConcurrencyUtilHooks.isDone(this));
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                }
            };
            new Running(() -> run(task)).end();
        }
        long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(took < 1_500, took + " ms for 20 tasks, each of which waited for itself");
    }

    /** Says it is done when a woven get of no time finds it so. */
    private static class AsksItself extends FutureTask<Integer> {
        private int asked;

        AsksItself(Callable<Integer> work) {
            super(work);
        }

        @Override
        public boolean isDone() {
            asked++;
            try {
                AgentConcurrencyUtilHooks.get(erased(this), 0, TimeUnit.NANOSECONDS);
                return true;
            } catch (TimeoutException stillRuns) {
                return false;
            } catch (Exception e) {
                return true;
            }
        }
    }

    @Test
    @DisplayName("a task whose isDone() is a get of no time answers as it does without the agent, and only when it is asked")
    void anIsDoneThatGetsIsNotAskedByTheGet() throws Exception {
        AsksItself task = new AsksItself(() -> 1);
        assertFalse(AgentConcurrencyUtilHooks.isDone(task));
        run(task);
        assertTrue(AgentConcurrencyUtilHooks.isDone(task));
        assertEquals(2, task.asked);
        assertEquals(1, AgentConcurrencyUtilHooks.get(erased(task)));
        assertEquals(1, AgentConcurrencyUtilHooks.get(erased(task), 1, TimeUnit.SECONDS));
        assertEquals(2, task.asked, "and nobody asked it since");
    }

    @Test
    @DisplayName("a future of the program's own whose isDone() is a get of no time ends")
    void aFutureThatIsNoneOfTheJdksEnds() throws Exception {
        class Plain implements Future<Integer> {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                return false;
            }

            @Override
            public boolean isCancelled() {
                return false;
            }

            @Override
            public boolean isDone() {
                try {
                    return AgentConcurrencyUtilHooks.get(erased(this), 0, TimeUnit.NANOSECONDS) != null;
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            }

            @Override
            public Integer get() {
                return 1;
            }

            @Override
            public Integer get(long timeout, TimeUnit unit) {
                return 1;
            }
        }
        Future<Integer> plain = new Plain();
        assertEquals(1, AgentConcurrencyUtilHooks.get(erased(plain)));
        assertTrue(AgentConcurrencyUtilHooks.isDone(plain));
    }

    /** A future of the program's own, done when it is told so. */
    private static class Own implements Future<Integer> {
        volatile boolean done;
        int asked;

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            return false;
        }

        @Override
        public boolean isCancelled() {
            throw new UnsupportedOperationException("not asked by the program");
        }

        @Override
        public boolean isDone() {
            asked++;
            return done;
        }

        @Override
        public Integer get() {
            return 1;
        }

        @Override
        public Integer get(long timeout, TimeUnit unit) {
            return 1;
        }
    }

    @Test
    @DisplayName("a get asks a future of the program's own once whether it is done, and minds no answer")
    void anOwnFutureIsAskedOnce() throws Exception {
        Own own = new Own();
        AgentConcurrencyUtilHooks.get(erased(own));
        assertEquals(1, own.asked);
        AgentConcurrencyUtilHooks.get(erased(own), 1, TimeUnit.SECONDS);
        assertEquals(2, own.asked);
        Own failing = new Own() {
            @Override
            public boolean isDone() {
                throw new AssertionError("mine");
            }
        };
        assertEquals(1, AgentConcurrencyUtilHooks.get(erased(failing)));
        class Counting extends CompletableFuture<Integer> {
            int asked;

            @Override
            public boolean isDone() {
                asked++;
                return super.isDone();
            }

            @Override
            public Integer join() {
                return 1; // the JDK's asks as well, by itself
            }
        }
        Counting counting = new Counting();
        AgentConcurrencyUtilHooks.join(erased(counting));
        assertEquals(0, counting.asked, "the JDK's part of it knows");
    }

    @Test
    @DisplayName("a proxy made with the loader of Future is no class of the JDK's")
    void aProxyOfTheBootLoaderEnds() throws Exception {
        Future<?> proxy = (Future<?>) Proxy.newProxyInstance(Future.class.getClassLoader(), new Class<?>[] {Future.class},
                (self, method, arguments) -> switch (method.getName()) {
                    case "isDone" -> AgentConcurrencyUtilHooks.get(erased((Future<?>) self), 0, TimeUnit.NANOSECONDS) != null;
                    case "get" -> 1;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        assertEquals(1, AgentConcurrencyUtilHooks.get(erased(proxy)));
    }

    /** {@return what is said of a callback that gets {@code future}} */
    private static String gettingInACallback(Future<?> future) {
        AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        AsyncTestContext.install(context);
        try {
            CompletableFuture<Object> go = new CompletableFuture<>();
            AgentConcurrencyUtilHooks.thenRun(go, () -> {
                try {
                    AgentConcurrencyUtilHooks.get(erased(future));
                } catch (InterruptedException | ExecutionException e) {
                    throw new AssertionError(e);
                }
            });
            AgentConcurrencyUtilHooks.complete(go, "go");
            return AsyncTestContext.currentCfBlockingCallbackDetector().analyze().toString();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a callback blocks in the get of a future of the program's own that says it is not done, and in no other")
    void aCallbackBlocksInAFutureThatIsNotDone() throws Exception {
        String blocked = "Future.get";
        Own part = new Own();
        assertTrue(gettingInACallback(part).contains(blocked));
        part.done = true;
        assertFalse(gettingInACallback(part).contains(blocked));
        Own whole = new Own() {
            @Override
            public boolean isDone() { // as one made of others may
                try {
                    AsyncTestContext context = AsyncTestContext.agentContext();
                    assertTrue(context != null);
                    return AgentConcurrencyUtilHooks.get(erased(part), 0, TimeUnit.NANOSECONDS) != null
                            && AgentConcurrencyUtilHooks.get(erased(part), 0, TimeUnit.NANOSECONDS) != null;
                } catch (InterruptedException | ExecutionException | TimeoutException e) {
                    throw new AssertionError(e);
                }
            }
        };
        assertFalse(gettingInACallback(whole).contains(blocked), "both are done");
        class Settled extends FutureTask<Integer> {
            private volatile boolean settled;

            Settled() {
                super(() -> 1);
            }

            @Override
            public boolean isDone() {
                return settled;
            }

            @Override
            public Integer get() throws InterruptedException, ExecutionException {
                return super.get(); // and waits until it is settled
            }
        }
        Settled ran = new Settled();
        ran.run();
        assertTrue(gettingInACallback(ran).contains(blocked), "its own get waits for more than the run");
        ran.settled = true;
        assertFalse(gettingInACallback(ran).contains(blocked));
    }

    @Test
    @DisplayName("a task waits for another of its pool only while that is not done")
    void aTaskWaitsForASiblingThatIsNotDone() throws Exception {
        for (boolean done : List.of(true, false)) {
            AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build()));
            ExecutorService one = Executors.newFixedThreadPool(1);
            try {
                Callable<Object> asking = () -> {
                    Future<Object> sibling = AgentConcurrencyUtilHooks.submit(one, () -> "v");
                    if (done) {
                        sibling.cancel(false); // on a pool of one it is done in no other way
                        assertThrows(CancellationException.class, () -> AgentConcurrencyUtilHooks.get(sibling));
                    }
                    Class<? extends Exception> ends = done ? CancellationException.class : TimeoutException.class;
                    return assertThrows(ends, () -> AgentConcurrencyUtilHooks.get(sibling, 1, TimeUnit.MILLISECONDS));
                };
                AgentConcurrencyUtilHooks.submit(one, asking).get();
                assertEquals(!done, AsyncTestContext.currentExecutorDeadlockDetector().analyze().hasIssues(), "done: " + done);
            } finally {
                one.shutdownNow();
                AsyncTestContext.uninstall();
            }
        }
    }

    @Test
    @DisplayName("nobody asks a task for its hash or whether it equals another")
    void aTaskIsKnownByWhichItIs() throws Exception {
        class Unhashable extends FutureTask<Integer> {
            Unhashable(Callable<Integer> work) {
                super(work);
            }

            @Override
            public int hashCode() {
                throw new UnsupportedOperationException("not asked by the program");
            }

            @Override
            public boolean equals(Object other) {
                throw new UnsupportedOperationException("not asked by the program");
            }
        }
        FutureTask<Integer> run = new Unhashable(() -> 1);
        new Running(() -> run(run)).end();
        assertEquals(1, AgentConcurrencyUtilHooks.get(erased(run)));

        FutureTask<Integer> started = new Unhashable(() -> 2);
        AgentThreadHooks.threadTarget(started);
        Thread thread = new Thread(started);
        AgentThreadHooks.threadConstructed(thread);
        thread.start();
        assertEquals(2, AgentConcurrencyUtilHooks.get(erased(started)));
        thread.join();
    }

    @Test
    @DisplayName("of two threads that run one task, the one that did not do it orders nobody, and hides nothing")
    void onlyTheRunThatMadeItDoneCounts() throws InterruptedException {
        CountDownLatch inTheTask = new CountDownLatch(1);
        CountDownLatch otherLeft = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        FutureTask<Integer> task = new FutureTask<>(() -> {
            inTheTask.countDown();
            await(otherLeft);
            update("in the task");
            return 1;
        }) {
            @Override
            protected void done() { // which no agent has woven: the run is under way still when its reader comes
                done.countDown();
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
        };
        Running runs = new Running(() -> run(task));
        Running other = new Running(() -> {
            await(inTheTask);
            update("before");
            run(task); // does nothing
        });
        other.end();
        otherLeft.countDown();
        Running reader = new Running(() -> {
            await(done);
            assertEquals(1, AgentConcurrencyUtilHooks.get(erased(task)));
            update("before");
            update("in the task");
        });
        reader.end();
        runs.end();
        assertEquals(List.of("before"), reported());
    }

    /** Has {@code task} do {@code call} in the place of its {@code super.run()}, as the agent has a woven subclass do that. */
    private static void inItsRun(FutureTask<?> task, Consumer<FutureTask<?>> call) {
        try {
            AgentFutureTaskHooks.superTaskRun(task, MethodHandles.lookup().findVirtual(Consumer.class, "accept",
                    MethodType.methodType(void.class, Object.class)).bindTo(call));
        } catch (Throwable e) {
            throw new AssertionError(e);
        }
    }

    @Test
    @DisplayName("of two threads in a task at once, the one that leaves first does not speak for the one that did it (#2299)")
    void eachOfTwoInATaskSpeaksForItself() throws InterruptedException {
        CountDownLatch both = new CountDownLatch(2);
        CountDownLatch done = new CountDownLatch(1);
        CountDownLatch otherLeft = new CountDownLatch(1);
        FutureTask<Integer> task = new FutureTask<>(() -> {
            update("in the task");
            return 1;
        });
        Running runs = new Running(() -> inItsRun(task, own -> {
            both.countDown();
            awaitOrFail(both);
            own.run();
            done.countDown();
            awaitOrFail(otherLeft);
        }));
        Running other = new Running(() -> {
            inItsRun(task, own -> {
                both.countDown();
                awaitOrFail(done);
                own.run(); // does nothing
            });
            otherLeft.countDown();
        });
        other.end();
        runs.end();
        new Running(() -> {
            assertEquals(1, AgentConcurrencyUtilHooks.get(erased(task)));
            update("in the task");
        }).end();
        assertEquals(List.of(), reported());
    }

    @Test
    @DisplayName("nor for the thread that was started for the task (#2299)")
    void whoIsInATaskBesideItsThreadSpeaksForItself() throws InterruptedException {
        FutureTask<Integer> task = new FutureTask<>(() -> {
            update("in the task");
            return 1;
        });
        AgentThreadHooks.threadTarget(task);
        Thread thread = new Thread(task);
        AgentThreadHooks.threadConstructed(thread);
        new Running(() -> inItsRun(task, own -> {
            thread.start(); // which nobody has told of
            try {
                thread.join();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            own.run(); // does nothing
        })).end();
        new Running(() -> {
            assertEquals(1, AgentConcurrencyUtilHooks.get(erased(task)));
            update("in the task");
        }).end();
        assertEquals(List.of(), reported());
    }

    @Test
    @DisplayName("a super call that finds the task done orders nobody, though nobody told who did it (#2299)")
    void aCallThatFindsTheTaskDoneSaysNothing() throws InterruptedException {
        FutureTask<Integer> task = new FutureTask<>(() -> 1);
        task.run(); // which no agent has woven
        new Running(() -> {
            update("before");
            inItsRun(task, FutureTask::run); // does nothing
        }).end();
        new Running(() -> {
            assertEquals(1, AgentConcurrencyUtilHooks.get(erased(task)));
            update("before");
        }).end();
        assertEquals(List.of("before"), reported());
    }

    @Test
    @DisplayName("a super call that leaves the task undone says nothing, and leaves the word to the one that makes it done (#2299)")
    void aCallThatLeavesTheTaskUndoneSaysNothing() throws InterruptedException {
        FutureTask<Integer> task = new FutureTask<>(() -> {
            update("in the task");
            return 1;
        });
        new Running(() -> {
            update("before");
            inItsRun(task, own -> { });
        }).end();
        new Running(() -> inItsRun(task, FutureTask::run)).end();
        new Running(() -> {
            assertEquals(1, AgentConcurrencyUtilHooks.get(erased(task)));
            update("before");
            update("in the task");
        }).end();
        assertEquals(List.of("before"), reported());
    }

    @Test
    @DisplayName("a super call of a task that was cancelled meanwhile orders nobody (#2299)")
    void aTaskCancelledInItsRunSaysNothing() throws InterruptedException {
        FutureTask<Integer> task = new FutureTask<>(() -> 1);
        new Running(() -> inItsRun(task, own -> {
            update("in the task");
            own.cancel(false); // which nobody has told of
        })).end();
        new Running(() -> {
            assertTrue(AgentConcurrencyUtilHooks.isCancelled(erased(task)));
            update("in the task");
        }).end();
        assertEquals(List.of("in the task"), reported());
    }

    /** A task whose own {@code cancel} updates before and after its super call, which goes by the hook as in a woven class. */
    private final class OwnCancel extends FutureTask<Integer> {
        OwnCancel() {
            super(() -> 1);
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            update("before");
            try {
                boolean cancelled = AgentFutureTaskHooks.superTaskCancel(this, mayInterruptIfRunning, MethodHandles.lookup()
                        .findSpecial(FutureTask.class, "cancel", MethodType.methodType(boolean.class, boolean.class), OwnCancel.class));
                update("after");
                return cancelled;
            } catch (Throwable e) {
                throw new AssertionError(e);
            }
        }
    }

    @Test
    @DisplayName("whoever finds a task cancelled comes after what its own cancel() did before the super call, and not after the rest (#2301)")
    void aCancelOfItsOwnOrders() throws InterruptedException {
        FutureTask<Integer> task = new OwnCancel();
        new Running(() -> assertTrue(AgentConcurrencyUtilHooks.cancel(task, false))).end();
        new Running(() -> {
            assertTrue(AgentConcurrencyUtilHooks.isCancelled(task));
            update("before");
            update("after");
        }).end();
        assertEquals(List.of("after"), reported());
    }

    @Test
    @DisplayName("a cancel of its own that comes too late orders nobody (#2301)")
    void aCancelOfItsOwnThatComesTooLateOrdersNobody() throws InterruptedException {
        FutureTask<Integer> task = new OwnCancel();
        new Running(() -> run(task)).end();
        new Running(() -> assertFalse(AgentConcurrencyUtilHooks.cancel(task, true))).end();
        new Running(() -> {
            assertEquals(1, AgentConcurrencyUtilHooks.get(erased(task)));
            update("before");
        }).end();
        assertEquals(List.of("before"), reported());
    }

    @Test
    @DisplayName("whoever takes a task out of a queue comes after the thread that put it there, and not after its run (#2298)")
    void whoeverTakesATaskHasNotFoundItDone() throws InterruptedException {
        LinkedBlockingQueue<Object> queue = new LinkedBlockingQueue<>();
        FutureTask<Integer> task = new FutureTask<>(() -> {
            update("in the task");
            return 1;
        });
        new Running(() -> {
            update("before");
            AgentConcurrencyUtilHooks.put(queue, task);
        }).end();
        new Running(() -> run(task)).end();
        new Running(() -> {
            assertTrue(AgentConcurrencyUtilHooks.take(queue) == task);
            update("before");
            update("in the task");
        }).end();
        assertEquals(List.of("in the task"), reported());
    }

    @Test
    @DisplayName("a callable made of a task orders the task's reader, and is the JDK's to look at (#2299)")
    void aCallableMadeOfATaskOrders() throws InterruptedException {
        for (boolean value : List.of(false, true)) {
            Box shared = new Box();
            RaceConditionDetector own = new RaceConditionDetector();
            FutureTask<Integer> task = new FutureTask<>(() -> {
                update(own, shared, "in the task");
                return 1;
            });
            Callable<Object> callable = value ? AgentConcurrencyUtilHooks.executorsCallable(task, "value")
                    : AgentConcurrencyUtilHooks.executorsCallable(task);
            assertTrue(callable.toString().endsWith("[Wrapped task = " + task + "]"), callable.toString());
            new Running(() -> assertEquals(value ? "value" : null, callable.call())).end();
            new Running(() -> {
                assertEquals(1, AgentConcurrencyUtilHooks.get(erased(task)));
                update(own, shared, "in the task");
            }).end();
            assertEquals(List.of(), reported(own), "with a value: " + value);
        }
        assertThrows(NullPointerException.class, () -> AgentConcurrencyUtilHooks.executorsCallable(null));
    }

    /** A task whose class the agent has woven, and so is its superclass, whose {@code done()} it calls. */
    private FutureTask<Integer> withAWovenDone() {
        return new FutureTask<>(() -> {
            update("in the task");
            return 1;
        }) {
            @Override
            protected void done() {
                AgentFutureTaskHooks.futureTaskDone(this);
                update("after");
                AgentFutureTaskHooks.futureTaskDone(this);
            }
        };
    }

    private void readBoth(FutureTask<Integer> task) throws InterruptedException {
        new Running(() -> {
            assertEquals(1, AgentConcurrencyUtilHooks.get(erased(task)));
            update("in the task");
            update("after");
        }).end();
    }

    @Test
    @DisplayName("what a done() does after the task was done races with a reader, however late that is")
    void aDoneOrdersNobody() throws InterruptedException {
        FutureTask<Integer> task = withAWovenDone();
        new Running(() -> run(task)).end();
        readBoth(task);
        assertEquals(List.of("after"), reported());
    }

    @Test
    @DisplayName("nor does the end of the thread the task was started on order its reader after the done()")
    void aThreadThatEndedOrdersNobodyAfterTheDone() throws InterruptedException {
        FutureTask<Integer> task = withAWovenDone();
        AgentThreadHooks.threadTarget(task);
        Thread thread = new Thread(task);
        AgentThreadHooks.threadConstructed(thread);
        thread.start();
        thread.join(); // which no agent has woven
        readBoth(task);
        assertEquals(List.of("after"), reported());
    }

    @Test
    @DisplayName("a task that a stage runs orders its reader")
    void aTaskGivenToAStageOrders() throws InterruptedException {
        FutureTask<Integer> task = new FutureTask<>(() -> {
            update("in the task");
            return 1;
        });
        CompletableFuture<Object> first = new CompletableFuture<>();
        AgentConcurrencyUtilHooks.thenRun(first, task);
        new Running(() -> first.complete("go")).end();
        new Running(() -> {
            assertEquals(1, AgentConcurrencyUtilHooks.get(erased(task)));
            update("in the task");
        }).end();
        assertEquals(List.of(), reported());
    }

    @Test
    @DisplayName("a reader waits neither for a done() that lasts nor for a run that has ended")
    void aReaderIsNotKeptWaiting() throws InterruptedException {
        long waited = 0;
        for (int i = 0; i < 40; i++) {
            boolean lasts = i % 2 == 0;
            CountDownLatch done = new CountDownLatch(1);
            CountDownLatch read = new CountDownLatch(1);
            FutureTask<Integer> task = new FutureTask<>(() -> 1) {
                @Override
                protected void done() {
                    if (lasts) {
                        AgentFutureTaskHooks.futureTaskDone(this);
                        done.countDown();
                        try {
                            await(read);
                        } catch (InterruptedException e) {
                            throw new AssertionError(e);
                        }
                    }
                }
            };
            Running runs = new Running(() -> run(task));
            if (lasts) {
                await(done);
            } else {
                runs.end();
            }
            long start = System.nanoTime();
            assertTrue(AgentConcurrencyUtilHooks.isDone(task));
            waited += System.nanoTime() - start;
            read.countDown();
            runs.end();
        }
        assertTrue(waited < TimeUnit.MILLISECONDS.toNanos(1_000), waited / 1_000_000 + " ms for 40 reads, of which none has to wait");
    }

    @Test
    @DisplayName("a run that leaves the task to be run again orders nobody")
    void aRunThatDoesNotEndTheTaskSaysNothing() throws InterruptedException {
        aRunThatDoesNotEndTheTaskSaysNothing(new FutureTask<>(() -> {
            update("in the task");
            return 1;
        }) {
            @Override
            public void run() {
                runAndReset();
            }
        });
    }

    @Test
    @DisplayName("nor does one of a class with an isDone() of its own")
    void aRunThatDoesNotEndATaskWithAnAnswerOfItsOwnSaysNothing() throws InterruptedException {
        aRunThatDoesNotEndTheTaskSaysNothing(new FutureTask<>(() -> {
            update("in the task");
            return 1;
        }) {
            @Override
            public void run() {
                runAndReset();
            }

            @Override
            public boolean isDone() {
                return super.isDone();
            }
        });
    }

    private void aRunThatDoesNotEndTheTaskSaysNothing(FutureTask<Integer> again) throws InterruptedException {
        new Running(() -> run(again)).end();
        assertFalse(again.isDone());
        assertTrue(again.cancel(false)); // which no agent has woven
        new Running(() -> {
            assertTrue(AgentConcurrencyUtilHooks.isDone(again));
            update("in the task");
        }).end();
        assertEquals(List.of("in the task"), reported());
    }

    @Test
    @DisplayName("a latch that periodic runs count down orders whoever waited for it after them")
    void aLatchOfPeriodicRunsOrders() throws InterruptedException {
        pool = new ScheduledThreadPoolExecutor(1);
        CountDownLatch two = new CountDownLatch(2);
        AtomicInteger runs = new AtomicInteger();
        try {
            new Running(() -> AgentConcurrencyUtilHooks.scheduleAtFixedRate(pool, () -> {
                if (runs.getAndIncrement() < 2) {
                    update("in the task");
                }
                AgentConcurrencyUtilHooks.countDown(two);
            }, 0, 1, TimeUnit.MILLISECONDS)).end();
            new Running(() -> {
                AgentConcurrencyUtilHooks.await(two);
                update("in the task");
            }).end();
        } finally {
            pool.shutdownNow();
        }
        assertEquals(List.of(), reported());
    }

    /** Schedules a task that updates in each run, and answers with its future once it ran. */
    private ScheduledThreadPoolExecutor pool;

    private Future<?> repeated() throws InterruptedException {
        pool = new ScheduledThreadPoolExecutor(1);
        CountDownLatch ran = new CountDownLatch(2);
        Future<?> future = AgentConcurrencyUtilHooks.scheduleAtFixedRate(pool, () -> {
            update("in the task");
            ran.countDown();
        }, 0, 1, TimeUnit.MILLISECONDS);
        await(ran);
        return future;
    }

    private void readOnceCancelled(Future<?> future) throws Exception {
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        try {
            AgentConcurrencyUtilHooks.get(erased(future));
        } catch (CancellationException expected) {
            update("in the task");
            return;
        }
        throw new AssertionError("not cancelled");
    }

    @Test
    @DisplayName("a pool told to go on with its periodic tasks once shut down cancels them all the same when it is stopped")
    void aStoppedPoolCancels() throws InterruptedException {
        CountDownLatch stopped = new CountDownLatch(1);
        CountDownLatch inTheRun = new CountDownLatch(1);
        new Running(() -> {
            pool = new ScheduledThreadPoolExecutor(1);
            pool.setContinueExistingPeriodicTasksAfterShutdownPolicy(true);
            Future<?> future = AgentConcurrencyUtilHooks.scheduleAtFixedRate(pool, () -> {
                inTheRun.countDown();
                while (stopped.getCount() > 0) {
                    Thread.onSpinWait(); // the shutdownNow interrupts the run, and cancels it once it has ended
                }
                update("in the task");
            }, 0, 1, TimeUnit.MILLISECONDS);
            await(inTheRun);
            pool.shutdownNow();
            stopped.countDown();
            readOnceCancelled(future);
        }).end();
        assertEquals(List.of(), reported());
    }

    @Test
    @DisplayName("what a container of futures releases into one is not taken for a cancel of it")
    void aContainerCancelsNothing() throws InterruptedException {
        new Running(() -> {
            Future<?> future = repeated();
            HappensBefore.release(future); // as a container or a volatile field may
            pool.shutdown();
            readOnceCancelled(future);
        }).end();
        assertEquals(List.of(), reported());
    }

    @Test
    @DisplayName("a cancel of a future that many others came after is not taken for the pool's")
    void aCancelIsNotTakenForThePools() throws InterruptedException {
        new Running(() -> {
            Future<?> future = repeated();
            pushOut();
            new Running(() -> assertTrue(AgentConcurrencyUtilHooks.cancel(future, false))).end();
            pool.shutdown();
            readOnceCancelled(future);
        }).end();
        assertEquals(List.of("in the task"), reported());
    }

    @Test
    @DisplayName("nor is one that others pushed out before the reader looked")
    void aForgottenCancelIsNotTakenForThePools() throws InterruptedException {
        new Running(() -> {
            Future<?> future = repeated();
            pushOut();
            new Running(() -> assertTrue(AgentConcurrencyUtilHooks.cancel(future, false))).end();
            pushOut();
            pool.shutdown();
            readOnceCancelled(future);
        }).end();
        assertEquals(List.of("in the task"), reported());
    }

    private static void pushOut() {
        for (int i = 0; i < 100_000; i++) {
            FinishedFutures.remember(new Object(), new FinishedFutures.Outcome(false));
        }
    }

    @Test
    @DisplayName("nor is one that is still going on, though the future is cancelled already")
    void aCancelUnderWayIsNotTakenForThePools() throws InterruptedException {
        new Running(() -> {
            Future<?> future = repeated();
            // What the hook does around the call, which has not come back yet.
            FinishedFutures.Completion cancelling = FinishedFutures.Completion.of(future, null);
            assertTrue(future.cancel(false));
            pool.shutdown();
            readOnceCancelled(future);
            cancelling.returned(true);
        }).end();
        assertEquals(List.of("in the task"), reported());
    }

    @Test
    @DisplayName("nor is one in code that is not woven, while the pool goes on")
    void aCancelInAnOpenPoolIsNotThePools() throws InterruptedException {
        new Running(() -> {
            Future<?> future = repeated();
            assertTrue(future.cancel(false));
            assertTrue(AgentConcurrencyUtilHooks.isCancelled(future));
            update("in the task");
            pool.shutdown();
        }).end();
        assertEquals(List.of("in the task"), reported());
    }

    @Test
    @DisplayName("a pool that is gone had been shut down")
    void aCollectedPoolCancelled() throws InterruptedException {
        FutureTask<Integer> future = new FutureTask<>(() -> 1);
        new Running(() -> {
            update("in the task");
            FinishedFutures.Outcome outcome = new FinishedFutures.Outcome(false);
            outcome.ranUntil(HappensBefore.taskSubmitted(), new WeakReference<>(null));
            FinishedFutures.remember(future, outcome);
            future.cancel(false);
        }).end();
        new Running(() -> {
            assertTrue(AgentConcurrencyUtilHooks.isCancelled(future));
            update("in the task");
        }).end();
        assertEquals(List.of(), reported());
    }

    @Test
    @DisplayName("a cancel of what a stopped pool hands back comes after the last run")
    void aCancelOfADrainedTaskOrders() throws InterruptedException {
        AtomicReference<@Nullable Future<?>> scheduled = new AtomicReference<>();
        new Running(() -> {
            pool = new ScheduledThreadPoolExecutor(1);
            CountDownLatch ran = new CountDownLatch(1);
            scheduled.set(AgentConcurrencyUtilHooks.scheduleAtFixedRate(pool, () -> {
                update("in the task");
                ran.countDown();
            }, 0, 1, TimeUnit.DAYS));
            await(ran);
            while (pool.getQueue().isEmpty()) {
                Thread.onSpinWait(); // the run is over once it waits for the next
            }
            List<Runnable> drained = AgentConcurrencyUtilHooks.shutdownNow(pool);
            assertEquals(1, drained.size());
            assertTrue(AgentConcurrencyUtilHooks.cancel((Future<?>) drained.get(0), false));
        }).end();
        new Running(() -> readOnceCancelled(scheduled.get())).end();
        assertEquals(List.of(), reported());
    }

    @Test
    @DisplayName("whoever finds a pool shut down, ended, or one of its periodic tasks cancelled by it comes after the thread that shut it down")
    void aShutdownOrders() throws InterruptedException {
        List<Consumer<ExecutorService>> ends = List.of(AgentConcurrencyUtilHooks::shutdown, AgentConcurrencyUtilHooks::shutdownNow,
                AgentConcurrencyUtilHooks::closeExecutor);
        for (Consumer<ExecutorService> end : ends) {
            for (int asked = 0; asked < 4; asked++) {
                int how = asked;
                Box shared = new Box(); // one of its own: nothing orders this pair of threads after the pair before
                AtomicReference<@Nullable Future<?>> scheduled = new AtomicReference<>();
                new Running(() -> {
                    pool = new ScheduledThreadPoolExecutor(1);
                    scheduled.set(AgentConcurrencyUtilHooks.scheduleAtFixedRate(pool, () -> { }, 1, 1, TimeUnit.DAYS));
                    update(shared, "before");
                    end.accept(pool);
                }).end();
                new Running(() -> {
                    switch (how) {
                        case 0 -> assertTrue(AgentConcurrencyUtilHooks.isShutdown(pool));
                        case 1 -> {
                            while (!AgentConcurrencyUtilHooks.isTerminated(pool)) {
                                Thread.onSpinWait(); // its thread is still ending
                            }
                        }
                        case 2 -> assertTrue(AgentConcurrencyUtilHooks.awaitTermination(pool, 30, TimeUnit.SECONDS));
                        default -> {
                            if (end != ends.get(1)) { // a shutdownNow cancels none
                                assertTrue(AgentConcurrencyUtilHooks.isCancelled(scheduled.get()));
                            }
                        }
                    }
                    if (how < 3 || end != ends.get(1)) {
                        update(shared, "before");
                    }
                }).end();
                assertEquals(List.of(), reported(), "way " + ends.indexOf(end) + ", asked " + how);
            }
        }
        CountDownLatch begun = new CountDownLatch(1);
        CountDownLatch asked = new CountDownLatch(1);
        ExecutorService slow = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>()) {
            @Override
            public void shutdown() {
                begun.countDown();
                awaitOrFail(asked);
                super.shutdown();
            }
        };
        Running shuttingDown = new Running(() -> {
            update("after");
            AgentConcurrencyUtilHooks.shutdown(slow);
        });
        await(begun);
        new Running(() -> {
            assertFalse(AgentConcurrencyUtilHooks.isShutdown(slow));
            update("after");
        }).end();
        asked.countDown();
        shuttingDown.end();
        assertEquals(List.of("after"), reported(), "whoever finds it open comes after nobody");
    }

    @Test
    @DisplayName("whoever shuts down a pool that is shut down already comes before nobody, and after the one that did")
    void aSecondShutdownOrdersNobody() throws InterruptedException {
        List<Consumer<ExecutorService>> ends = List.of(AgentConcurrencyUtilHooks::shutdown, AgentConcurrencyUtilHooks::shutdownNow,
                AgentConcurrencyUtilHooks::closeExecutor);
        for (Consumer<ExecutorService> end : ends) {
            for (ExecutorService ended : List.of(new ScheduledThreadPoolExecutor(1), new ForkJoinPool(1), Executors.newSingleThreadExecutor())) {
                RaceConditionDetector own = new RaceConditionDetector();
                Box shared = new Box();
                new Running(() -> {
                    update(own, shared, "before");
                    AgentConcurrencyUtilHooks.shutdown(ended);
                }).end();
                new Running(() -> {
                    update(own, shared, "after");
                    end.accept(ended);
                    update(own, shared, "before");
                }).end();
                new Running(() -> {
                    assertTrue(AgentConcurrencyUtilHooks.isShutdown(ended));
                    update(own, shared, "after");
                }).end();
                assertEquals(List.of("after"), reported(own), "way " + ends.indexOf(end) + ", " + ended);
            }
        }
    }

    @Test
    @DisplayName("whoever finds a pool shut down while the call that does so is under way comes after its caller")
    void aShutdownUnderWayOrders() throws InterruptedException {
        CountDownLatch shutDown = new CountDownLatch(1);
        CountDownLatch seen = new CountDownLatch(1);
        ExecutorService slow = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>()) {
            @Override
            public void shutdown() {
                super.shutdown();
                shutDown.countDown();
                awaitOrFail(seen);
            }
        };
        ExecutorService wrapped = AgentConcurrencyUtilHooks.unconfigurableExecutorService(slow);
        Running shuttingDown = new Running(() -> {
            update("before");
            AgentConcurrencyUtilHooks.shutdown(wrapped);
        });
        await(shutDown);
        new Running(() -> {
            assertTrue(AgentConcurrencyUtilHooks.isShutdown(slow));
            update("before");
        }).end();
        seen.countDown();
        shuttingDown.end();
        assertEquals(List.of(), reported());
    }

    @Test
    @DisplayName("whoever is refused by a pool that was shut down, or finds it ending, comes after the thread that shut it down")
    void aRefusalOrders() throws InterruptedException {
        List<Step> finds = List.of(
                () -> assertThrows(RejectedExecutionException.class, () -> AgentConcurrencyUtilHooks.execute(pool, () -> { })),
                () -> assertThrows(RejectedExecutionException.class, () -> AgentConcurrencyUtilHooks.submit(pool, () -> "v")),
                () -> assertThrows(RejectedExecutionException.class,
                        () -> AgentConcurrencyUtilHooks.schedule(pool, (Runnable) () -> { }, 1, TimeUnit.DAYS)),
                () -> assertThrows(RejectedExecutionException.class,
                        () -> AgentConcurrencyUtilHooks.schedule(pool, () -> "v", 1, TimeUnit.DAYS)),
                () -> assertThrows(RejectedExecutionException.class,
                        () -> AgentConcurrencyUtilHooks.scheduleAtFixedRate(pool, () -> { }, 1, 1, TimeUnit.DAYS)),
                () -> assertTrue(AgentConcurrencyUtilHooks.isTerminating(pool)));
        for (Step find : finds) {
            CountDownLatch end = new CountDownLatch(1);
            Box shared = new Box();
            new Running(() -> {
                pool = new ScheduledThreadPoolExecutor(1);
                pool.execute(() -> awaitOrFail(end)); // so it goes on ending
                update(shared, "before");
                AgentConcurrencyUtilHooks.shutdown(pool);
            }).end();
            new Running(() -> {
                find.run();
                update(shared, "before");
            }).end();
            end.countDown();
            assertEquals(List.of(), reported(), "way " + finds.indexOf(find));
        }
    }

    @Test
    @DisplayName("whoever is refused by a pool that is full comes after nobody")
    void aRefusalOfAFullPoolOrdersNobody() throws InterruptedException {
        CountDownLatch end = new CountDownLatch(1);
        CountDownLatch refused = new CountDownLatch(1);
        ExecutorService full = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new SynchronousQueue<>()) {
            @Override
            public void shutdown() {
                awaitOrFail(refused);
                super.shutdown();
            }
        };
        full.execute(() -> awaitOrFail(end));
        CountDownLatch updated = new CountDownLatch(1);
        Running shuttingDown = new Running(() -> {
            update("after");
            updated.countDown();
            AgentConcurrencyUtilHooks.shutdown(full);
        });
        await(updated);
        new Running(() -> {
            assertThrows(RejectedExecutionException.class, () -> AgentConcurrencyUtilHooks.execute(full, () -> { }));
            assertFalse(AgentConcurrencyUtilHooks.isTerminating((ThreadPoolExecutor) full));
            update("after");
        }).end();
        refused.countDown();
        shuttingDown.end();
        end.countDown();
        assertEquals(List.of("after"), reported());
    }

    @Test
    @DisplayName("a call that a shut-down pool fails for another reason orders nobody")
    void aFailureThatIsNoRefusalOrdersNobody() throws InterruptedException {
        new Running(() -> {
            pool = new ScheduledThreadPoolExecutor(1);
            update("after");
            AgentConcurrencyUtilHooks.shutdown(pool);
        }).end();
        new Running(() -> {
            assertThrows(NullPointerException.class,
                    () -> AgentConcurrencyUtilHooks.schedule(pool, (Runnable) null, 1, TimeUnit.DAYS));
            update("after");
        }).end();
        assertEquals(List.of("after"), reported(), "the pool did not say that it was shut down");
    }

    @Test
    @DisplayName("whoever finds a delayed task cancelled comes after the shutdown that did it, and not after one that did not")
    void aDelayedTaskCancelledByAShutdownOrders() throws InterruptedException {
        for (boolean byHand : List.of(false, true)) {
            for (boolean value : List.of(false, true)) {
                RaceConditionDetector own = new RaceConditionDetector();
                Box shared = new Box();
                AtomicReference<@Nullable Future<?>> scheduled = new AtomicReference<>();
                new Running(() -> {
                    pool = new ScheduledThreadPoolExecutor(1);
                    pool.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
                    scheduled.set(value ? AgentConcurrencyUtilHooks.schedule(pool, () -> "v", 1, TimeUnit.DAYS)
                            : AgentConcurrencyUtilHooks.schedule(pool, (Runnable) () -> { }, 1, TimeUnit.DAYS));
                }).end();
                if (byHand) {
                    new Running(() -> assertTrue(AgentConcurrencyUtilHooks.cancel(scheduled.get(), false))).end();
                }
                new Running(() -> {
                    update(own, shared, "before");
                    AgentConcurrencyUtilHooks.shutdown(pool);
                }).end();
                new Running(() -> {
                    assertTrue(AgentConcurrencyUtilHooks.isCancelled(scheduled.get()));
                    update(own, shared, "before");
                }).end();
                assertEquals(byHand ? List.of("before") : List.of(), reported(own), "by hand: " + byHand + ", a value: " + value);
            }
        }
    }

    @Test
    @DisplayName("an executor that hands back no list at its end is left to do so")
    void aStubHandsBackNoList() {
        class Stub extends AbstractExecutorService {
            @Override
            public void shutdown() {
            }

            @Override
            public List<Runnable> shutdownNow() {
                return erased(null);
            }

            @Override
            public boolean isShutdown() {
                return true;
            }

            @Override
            public boolean isTerminated() {
                return true;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return true;
            }

            @Override
            public void execute(Runnable command) {
            }
        }
        assertNull(AgentConcurrencyUtilHooks.shutdownNow(new Stub()));
    }

    @Test
    @DisplayName("a pool that was shut down cancels its periodic tasks after their last run")
    void aPoolsOwnCancelOrders() throws InterruptedException {
        new Running(() -> {
            Future<?> future = repeated();
            pool.shutdown();
            readOnceCancelled(future);
        }).end();
        assertEquals(List.of(), reported());
    }
}
