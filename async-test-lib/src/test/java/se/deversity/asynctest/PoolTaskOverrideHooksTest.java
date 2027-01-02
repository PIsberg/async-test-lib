package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code ThreadPoolExecutor} whose task-facing overrides or rejection handler the agent wove, and
 * the pool's queue as woven code reads it (#1173).
 *
 * <p>The weaver inserts {@link AgentConcurrencyUtilHooks#poolTask} at the entry of a
 * {@code beforeExecute}, {@code afterExecute} or {@code rejectedExecution} and reports the class
 * through {@link AgentConcurrencyUtilHooks#poolTaskOverrideWoven}; the classes here do both by
 * hand, as the woven bytes would. Each test uses classes of its own, since the report is kept by
 * class name for the life of the JVM.
 */
class PoolTaskOverrideHooksTest {

    private final List<ThreadPoolExecutor> made = new ArrayList<>();

    @AfterEach
    void shutDown() {
        made.forEach(ThreadPoolExecutor::shutdownNow);
        AsyncTestContext.uninstall();
    }

    private static void installed() {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build()));
    }

    private <P extends ThreadPoolExecutor> P kept(P pool) {
        made.add(pool);
        return pool;
    }

    /** Occupies the pool's one thread until {@code release} opens, so later tasks queue. */
    private static void occupy(ThreadPoolExecutor pool, CountDownLatch release) {
        pool.execute(() -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /** A pool whose overrides the agent wove: each is handed what the caller gave. */
    static final class WovenPool extends ThreadPoolExecutor {
        final List<Runnable> before = new CopyOnWriteArrayList<>();
        final List<Runnable> after = new CopyOnWriteArrayList<>();

        WovenPool() {
            super(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        }

        @Override
        protected void beforeExecute(Thread worker, Runnable task) {
            before.add(AgentConcurrencyUtilHooks.poolTask(task));
        }

        @Override
        protected void afterExecute(Runnable task, Throwable thrown) {
            after.add(AgentConcurrencyUtilHooks.poolTask(task));
        }
    }

    /** The same overrides, in a class the agent never wove. */
    static final class UnwovenPool extends ThreadPoolExecutor {
        UnwovenPool() {
            super(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        }

        @Override
        protected void beforeExecute(Thread worker, Runnable task) {
            super.beforeExecute(worker, task);
        }
    }

    /** A rejection handler the agent wove. */
    static final class WovenHandler implements RejectedExecutionHandler {
        final List<Runnable> rejected = new CopyOnWriteArrayList<>();

        @Override
        public void rejectedExecution(Runnable task, ThreadPoolExecutor pool) {
            rejected.add(AgentConcurrencyUtilHooks.poolTask(task));
        }
    }

    @Test
    @DisplayName("a pool whose beforeExecute and afterExecute were woven is wrapped for, and both see the caller's task")
    void wovenOverridesAreWrappedFor() throws InterruptedException {
        AgentConcurrencyUtilHooks.poolTaskOverrideWoven(WovenPool.class.getName());
        installed();
        WovenPool pool = kept(new WovenPool());
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch ran = new CountDownLatch(1);
        occupy(pool, release);
        Runnable mine = ran::countDown;
        AgentConcurrencyUtilHooks.execute(pool, mine);

        assertNotSame(mine, pool.getQueue().peek(),
                "the task waits in the queue as the wrapper that orders it after the execute");
        release.countDown();
        assertTrue(ran.await(10, TimeUnit.SECONDS), "the task never ran");
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        assertTrue(pool.before.contains(mine), "beforeExecute was handed " + pool.before);
        assertTrue(pool.after.contains(mine), "afterExecute was handed " + pool.after);
    }

    @Test
    @DisplayName("a pool whose override was not woven is still left alone")
    void unwovenOverridesAreLeftAlone() {
        installed();
        UnwovenPool pool = kept(new UnwovenPool());
        CountDownLatch release = new CountDownLatch(1);
        try {
            occupy(pool, release);
            Runnable mine = () -> { };
            AgentConcurrencyUtilHooks.execute(pool, mine);

            assertSame(mine, pool.getQueue().peek(), "its beforeExecute would be handed a wrapper");
        } finally {
            release.countDown();
        }
    }

    @Test
    @DisplayName("a pool with a woven rejection handler is wrapped for, and the handler sees the caller's task")
    void wovenHandlerIsWrappedFor() {
        AgentConcurrencyUtilHooks.poolTaskOverrideWoven(WovenHandler.class.getName());
        installed();
        WovenHandler handler = new WovenHandler();
        ThreadPoolExecutor pool = kept(new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(1), handler));
        CountDownLatch release = new CountDownLatch(1);
        try {
            occupy(pool, release);
            Runnable queued = () -> { };
            Runnable refused = () -> { };
            AgentConcurrencyUtilHooks.execute(pool, queued);
            AgentConcurrencyUtilHooks.execute(pool, refused);

            assertNotSame(queued, pool.getQueue().peek(), "the queued task is wrapped");
            assertEquals(List.of(refused), handler.rejected, "the handler is handed the task itself");
        } finally {
            release.countDown();
        }
    }

    @Test
    @DisplayName("a pool with a lambda handler is wrapped for once the agent has marked the handler (#1238)")
    void aMarkedLambdaHandlerIsWrappedFor() {
        installed();
        List<Runnable> rejected = new CopyOnWriteArrayList<>();
        RejectedExecutionHandler marked = (task, pool) -> rejected.add(AgentConcurrencyUtilHooks.poolTask(task));
        AgentConcurrencyUtilHooks.rejectionHandlerMade(marked);
        RejectedExecutionHandler unmarked = (task, pool) -> rejected.add(task);
        for (RejectedExecutionHandler handler : List.of(marked, unmarked)) {
            rejected.clear();
            ThreadPoolExecutor pool = kept(new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(1), handler));
            CountDownLatch release = new CountDownLatch(1);
            try {
                occupy(pool, release);
                Runnable queued = () -> { };
                Runnable refused = () -> { };
                AgentConcurrencyUtilHooks.execute(pool, queued);
                AgentConcurrencyUtilHooks.execute(pool, refused);

                assertEquals(handler == unmarked, pool.getQueue().peek() == queued,
                        "only the marked handler's body was rewritten, so only its pool is wrapped for");
                assertEquals(List.of(refused), rejected, "either way the handler is handed the task itself");
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    @DisplayName("getQueue, as woven code reads it, holds the caller's tasks and removes them by those tasks")
    void wovenGetQueueShowsTheCallersTasks() {
        installed();
        ThreadPoolExecutor pool = kept(new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>()));
        CountDownLatch release = new CountDownLatch(1);
        try {
            occupy(pool, release);
            Runnable first = () -> { };
            Runnable second = () -> { };
            Runnable third = () -> { };
            AgentConcurrencyUtilHooks.execute(pool, first);
            AgentConcurrencyUtilHooks.execute(pool, second);
            AgentConcurrencyUtilHooks.execute(pool, third);
            assertNotSame(first, pool.getQueue().peek(), "premise: the pool queues wrappers");

            BlockingQueue<Runnable> queue = AgentConcurrencyUtilHooks.poolQueue(pool);
            assertEquals(3, queue.size());
            assertEquals(List.of(first, second, third), new ArrayList<>(queue), "iteration");
            assertSame(first, queue.peek());
            assertTrue(queue.contains(second));
            assertTrue(queue.remove(second), "removed by the caller's own task");
            assertFalse(queue.contains(second));
            assertEquals(2, pool.getQueue().size(), "the pool's own queue lost it");
            assertSame(first, queue.poll());
            List<Runnable> drained = new ArrayList<>();
            assertEquals(1, queue.drainTo(drained));
            assertEquals(List.of(third), drained);
            assertTrue(pool.getQueue().isEmpty());
        } finally {
            release.countDown();
        }
    }

    /** A pool whose {@code execute}, {@code remove} and {@code shutdownNow} make their super calls as woven ones do. */
    static class PassingOnPool extends ThreadPoolExecutor {
        private static final MethodHandle EXECUTE = superMethod("execute", void.class, Runnable.class);
        private static final MethodHandle REMOVE = superMethod("remove", boolean.class, Runnable.class);
        private static final MethodHandle SHUTDOWN_NOW = superMethod("shutdownNow", List.class);
        private static final MethodHandle SHUTDOWN = superMethod("shutdown", void.class);

        final List<Object> seen = new CopyOnWriteArrayList<>();

        PassingOnPool() {
            super(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(2));
        }

        private static MethodHandle superMethod(String name, Class<?> returns, Class<?>... takes) {
            try {
                return MethodHandles.lookup().findSpecial(ThreadPoolExecutor.class, name,
                        MethodType.methodType(returns, takes), PassingOnPool.class);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public void execute(Runnable task) {
            seen.add(task);
            try {
                AgentConcurrencyUtilHooks.superExecute(this, task, EXECUTE);
            } catch (RuntimeException e) {
                throw e;
            } catch (Throwable e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public boolean remove(Runnable task) {
            seen.add(task);
            try {
                return AgentConcurrencyUtilHooks.superRemove(this, task, REMOVE);
            } catch (Throwable e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public void shutdown() {
            seen.add("shutdown");
            try {
                AgentConcurrencyUtilHooks.superShutdown(this, SHUTDOWN);
            } catch (Throwable e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public List<Runnable> shutdownNow() {
            try {
                List<Runnable> left = AgentConcurrencyUtilHooks.superShutdownNow(this, SHUTDOWN_NOW);
                seen.addAll(left);
                return left;
            } catch (Throwable e) {
                throw new AssertionError(e);
            }
        }
    }

    /** The same pool in a class the agent never reported. */
    static final class UnreportedPool extends PassingOnPool {
        @Override
        public void execute(Runnable task) {
            super.execute(task);
        }
    }

    @Test
    @DisplayName("a task that a task of the pool executed runs on that pool, however it came into the queue")
    void aTaskQueuedOnTheWayRunsOnThePool() throws InterruptedException {
        AgentConcurrencyUtilHooks.poolSuperCallsWoven(PassingOnPool.class.getName());
        AgentConcurrencyUtilHooks.poolSuperCallsWoven(null);
        RejectedExecutionHandler queues = (task, pool) -> {
            pool.getQueue().clear();
            assertTrue(AgentConcurrencyUtilHooks.poolQueue(pool).offer(AgentConcurrencyUtilHooks.poolTask(task)));
        };
        AgentConcurrencyUtilHooks.rejectionHandlerMade(queues);
        ThreadPoolExecutor refusing = kept(new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1), queues));
        ThreadPoolExecutor full = kept(new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1),
                new ThreadPoolExecutor.CallerRunsPolicy()));
        CountDownLatch release = new CountDownLatch(1);
        occupy(full, release);
        full.execute(() -> { });
        try {
            for (ThreadPoolExecutor pool : List.of(kept(new PassingOnPool()), refusing)) {
                AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
                AsyncTestContext.install(context);
                CountDownLatch ended = new CountDownLatch(1);
                Runnable second = () -> {
                    try { // the thread runs this itself, inside the submit
                        AgentConcurrencyUtilHooks.submit(full, (Callable<Object>) () ->
                                AgentConcurrencyUtilHooks.invokeAll(pool, List.of(() -> "done"), 100, TimeUnit.MILLISECONDS));
                    } finally {
                        ended.countDown();
                    }
                };
                AgentConcurrencyUtilHooks.execute(pool, () -> { // the thread that hands over the second runs it later
                    if (pool == refusing) {
                        pool.getQueue().add(() -> { });
                    }
                    AgentConcurrencyUtilHooks.execute(pool, second);
                });
                assertTrue(ended.await(30, TimeUnit.SECONDS));
                assertTrue(context.executorDeadlockDetector.analyze().hasIssues(),
                        "what it waits for can only run on the waiting thread, on " + pool);
                AsyncTestContext.uninstall();
            }
        } finally {
            release.countDown();
        }
    }

    /** A queue that takes nothing while its pool's {@code execute} asks, as an eager pool's does, so the pool grows first. */
    static final class EagerQueue extends LinkedBlockingQueue<Runnable> {
        private static final long serialVersionUID = 1L;
        private static final MethodHandle OFFER = superMethod("offer", boolean.class, Object.class);
        private static final MethodHandle TIMED_OFFER =
                superMethod("offer", boolean.class, Object.class, long.class, TimeUnit.class);
        private static final MethodHandle PUT = superMethod("put", void.class, Object.class);

        volatile boolean refuses;

        EagerQueue(int capacity) {
            super(capacity);
        }

        private static MethodHandle superMethod(String name, Class<?> returns, Class<?>... takes) {
            try {
                return MethodHandles.lookup().findSpecial(LinkedBlockingQueue.class, name,
                        MethodType.methodType(returns, takes), EagerQueue.class);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public boolean offer(Runnable task) {
            return !refuses && super.offer(task);
        }
    }

    /** One of the ways a pool puts a task its super call refused into its queue after all. */
    private interface Requeue {
        boolean into(EagerQueue queue, Object task) throws Throwable;
    }

    /** A pool that queues a refused task itself, as Tomcat's and Dubbo's do (#2229). */
    static final class EagerPool extends ThreadPoolExecutor {
        private static final MethodHandle EXECUTE;

        static {
            try {
                EXECUTE = MethodHandles.lookup().findSpecial(ThreadPoolExecutor.class, "execute",
                        MethodType.methodType(void.class, Runnable.class), EagerPool.class);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        final EagerQueue queue;
        private final Requeue requeue;

        EagerPool(EagerQueue queue, Requeue requeue) {
            super(1, 1, 0, TimeUnit.SECONDS, queue);
            this.queue = queue;
            this.requeue = requeue;
        }

        @Override
        public void execute(Runnable task) {
            try {
                queue.refuses = true;
                try {
                    AgentConcurrencyUtilHooks.superExecute(this, task, EXECUTE);
                    return;
                } catch (RejectedExecutionException full) {
                    queue.refuses = false;
                    if (!requeue.into(queue, task)) {
                        throw full;
                    }
                }
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Throwable e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @SuppressWarnings("unchecked") // the hooks take the queue as woven code erases it
    private static BlockingQueue<Object> erased(EagerQueue queue) {
        return (BlockingQueue<Object>) (BlockingQueue<?>) queue;
    }

    private static Map<String, Requeue> requeues() {
        return Map.of(
                "offer", (queue, task) -> AgentConcurrencyUtilHooks.offer(erased(queue), task),
                "timed offer", (queue, task) -> AgentConcurrencyUtilHooks.offer(erased(queue), task, 1, TimeUnit.MILLISECONDS),
                "put", (queue, task) -> {
                    AgentConcurrencyUtilHooks.put(erased(queue), task);
                    return true;
                },
                "super.offer", (queue, task) -> AgentConcurrencyUtilHooks.superQueueOffer(queue, task, EagerQueue.OFFER),
                "timed super.offer", (queue, task) ->
                        AgentConcurrencyUtilHooks.superQueueOffer(queue, task, 1, TimeUnit.MILLISECONDS, EagerQueue.TIMED_OFFER),
                "super.put", (queue, task) -> {
                    AgentConcurrencyUtilHooks.superQueuePut(queue, task, EagerQueue.PUT);
                    return true;
                });
    }

    @Test
    @DisplayName("a refused task that its pool queues itself runs inside the run that handed it over, whichever call queued it (#2229)")
    void aRefusedTaskQueuedByItsPoolRunsInTheRun() throws InterruptedException {
        AgentConcurrencyUtilHooks.poolSuperCallsWoven(EagerPool.class.getName());
        Map<String, Requeue> forms = new HashMap<>(requeues());
        forms.put("unseen", (queue, task) -> queue.add((Runnable) task));
        for (Map.Entry<String, Requeue> form : forms.entrySet()) {
            EagerPool pool = kept(new EagerPool(new EagerQueue(1), form.getValue()));
            CountDownLatch release = new CountDownLatch(1);
            occupy(pool, release);
            AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
            AsyncTestContext.install(context);
            List<Object> during = new CopyOnWriteArrayList<>();
            CountDownLatch ran = new CountDownLatch(1);
            AgentConcurrencyUtilHooks.execute(pool, () -> {
                during.add(Optional.ofNullable(AsyncTestContext.agentContext()));
                ran.countDown();
            });
            AsyncTestContext.uninstall();
            release.countDown();
            assertTrue(ran.await(30, TimeUnit.SECONDS), form.getKey());
            assertEquals(List.of(form.getKey().equals("unseen") ? Optional.empty() : Optional.of(context)), during, form.getKey());
        }
    }

    @Test
    @DisplayName("a refused task that its pool's queue refuses as well is not queued, and its caller is told")
    void aTaskTheQueueRefusesAsWellIsNotQueued() {
        AgentConcurrencyUtilHooks.poolSuperCallsWoven(EagerPool.class.getName());
        for (Map.Entry<String, Requeue> form : requeues().entrySet()) {
            EagerPool pool = kept(new EagerPool(new EagerQueue(1), form.getValue()));
            CountDownLatch release = new CountDownLatch(1);
            occupy(pool, release);
            Runnable fills = () -> { };
            pool.queue.refuses = false;
            pool.queue.add(fills);
            installed();
            try {
                if (form.getKey().endsWith("put")) {
                    Thread.currentThread().interrupt(); // a put waits for room, so only an interrupt ends it
                    assertInstanceOf(InterruptedException.class, assertThrows(IllegalStateException.class,
                            () -> AgentConcurrencyUtilHooks.execute(pool, () -> { }), form.getKey()).getCause());
                } else {
                    assertThrows(RejectedExecutionException.class,
                            () -> AgentConcurrencyUtilHooks.execute(pool, () -> { }), form.getKey());
                }
                assertEquals(List.of(fills), List.copyOf(pool.queue), form.getKey());
            } finally {
                Thread.interrupted();
                AsyncTestContext.uninstall();
                release.countDown();
            }
        }
    }

    @Test
    @DisplayName("an element that is no task of a pool being called goes into the queue as it is")
    void anyOtherElementGoesIntoTheQueueAsItIs() throws Throwable {
        for (Map.Entry<String, Requeue> form : requeues().entrySet()) {
            EagerQueue queue = new EagerQueue(1);
            Runnable element = () -> { };
            assertTrue(form.getValue().into(queue, element), form.getKey());
            assertSame(element, queue.poll(), form.getKey());
        }
    }

    @Test
    @DisplayName("a pool whose super calls were woven queues the wrapper and sees the caller's tasks only (#1238)")
    void wovenSuperCallsAreWrappedFor() {
        AgentConcurrencyUtilHooks.poolSuperCallsWoven(PassingOnPool.class.getName());
        AgentConcurrencyUtilHooks.poolSuperCallsWoven(null);
        installed();
        PassingOnPool pool = kept(new PassingOnPool());
        CountDownLatch release = new CountDownLatch(1);
        try {
            occupy(pool, release);
            pool.seen.clear();
            Runnable first = () -> { };
            Runnable second = () -> { };
            Runnable refused = () -> { };
            Runnable unknown = () -> { };
            AgentConcurrencyUtilHooks.execute(pool, first);
            AgentConcurrencyUtilHooks.execute(pool, second);
            assertThrows(RejectedExecutionException.class, () -> AgentConcurrencyUtilHooks.execute(pool, refused));
            assertThrows(NullPointerException.class, () -> pool.execute(null));
            assertEquals(Arrays.asList(first, second, refused, null), pool.seen, "execute is handed the task itself");

            assertNotSame(first, pool.getQueue().peek(), "its super call queues the wrapper");
            assertEquals(List.of(first, second), new ArrayList<>(AgentConcurrencyUtilHooks.poolQueue(pool)));
            assertTrue(AgentConcurrencyUtilHooks.removeFromPool(pool, first));
            assertFalse(AgentConcurrencyUtilHooks.removeFromPool(pool, unknown));
            assertEquals(1, pool.getQueue().size());
            assertEquals(List.of(second), AgentConcurrencyUtilHooks.shutdownNow(pool));
            assertEquals(Arrays.asList(first, second, refused, null, first, unknown, second), pool.seen,
                    "remove is handed the task itself, and shutdownNow was given it");
        } finally {
            release.countDown();
        }
    }

    @Test
    @DisplayName("a pool whose shutdown was woven is shut down by it")
    void aWovenShutdownEndsThePool() {
        PassingOnPool pool = kept(new PassingOnPool());
        AgentConcurrencyUtilHooks.shutdown(pool);
        assertTrue(AgentConcurrencyUtilHooks.isShutdown(pool));
        assertEquals(List.of("shutdown"), pool.seen);
    }

    @Test
    @DisplayName("a task that reaches a woven super call by way of the JDK's submit is not wrapped (#1238)")
    void aTaskTheJdkHandsOverIsLeftAlone() throws Exception {
        AgentConcurrencyUtilHooks.poolSuperCallsWoven(PassingOnPool.class.getName());
        installed();
        PassingOnPool pool = kept(new PassingOnPool());
        CountDownLatch release = new CountDownLatch(1);
        try {
            occupy(pool, release);
            // Nothing woven made this submit, so nothing would order the task before a get on its future.
            Future<?> submitted = pool.submit(() -> { });
            assertSame(submitted, pool.getQueue().peek(), "the queue holds the JDK's own future");
            Runnable mine = () -> { };
            AgentConcurrencyUtilHooks.execute(pool, mine);
            assertEquals(List.of(submitted, mine), new ArrayList<>(AgentConcurrencyUtilHooks.poolQueue(pool)));
            release.countDown();
            submitted.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }
    }

    @Test
    @DisplayName("an execute override in a class whose super calls were not woven keeps its pool unwrapped")
    void unreportedSuperCallsAreLeftAlone() {
        AgentConcurrencyUtilHooks.poolSuperCallsWoven(PassingOnPool.class.getName());
        installed();
        UnreportedPool pool = kept(new UnreportedPool());
        CountDownLatch release = new CountDownLatch(1);
        try {
            occupy(pool, release);
            Runnable mine = () -> { };
            AgentConcurrencyUtilHooks.execute(pool, mine);
            assertSame(mine, pool.getQueue().peek());
            assertTrue(AgentConcurrencyUtilHooks.removeFromPool(pool, mine));
        } finally {
            release.countDown();
        }
    }

    /** A task a priority queue orders. */
    record Ranked(int rank, List<Integer> ran) implements Runnable, Comparable<Ranked> {
        @Override
        public void run() {
            ran.add(rank);
        }

        @Override
        public int compareTo(Ranked other) {
            return Integer.compare(rank, other.rank);
        }
    }

    @Test
    @DisplayName("a pool whose queue orders its tasks is given the caller's own, which the queue compares")
    void aQueueThatComparesItsTasksGetsTheCallersOwn() throws InterruptedException {
        installed();
        for (BlockingQueue<Runnable> queue : List.of(new PriorityBlockingQueue<Runnable>(),
                new PriorityBlockingQueue<Runnable>(11, Comparator.comparingInt(task -> ((Ranked) task).rank())))) {
            ThreadPoolExecutor pool = kept(new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, queue));
            CountDownLatch release = new CountDownLatch(1);
            List<Integer> ran = new CopyOnWriteArrayList<>();
            try {
                occupy(pool, release);
                for (int rank : new int[] {3, 1, 2}) {
                    AgentConcurrencyUtilHooks.execute(pool, new Ranked(rank, ran));
                }
            } finally {
                release.countDown();
            }
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(List.of(1, 2, 3), ran, "by rank, as without the agent");
        }
    }

    @Test
    @DisplayName("outside a run, getQueue hands back the pool's own queue")
    void getQueueOutsideARunIsThePoolsOwn() {
        ThreadPoolExecutor pool = kept(new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>()));
        assertSame(pool.getQueue(), AgentConcurrencyUtilHooks.poolQueue(pool));
    }
}
