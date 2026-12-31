package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.ThreadContextClassLoaderLeakDetector;
import se.deversity.asynctest.report.Violation;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The feeds of {@code THREAD_CONTEXT_CLASSLOADER_LEAK} (#2326): the test body, which the runner's own install and
 * uninstall frame, and a task given to an executor, through the hooks the agent weaves.
 */
class AgentContextClassLoaderHooksTest {

    private static final class PluginLoader extends ClassLoader {
        PluginLoader() {
            super("reports", AgentContextClassLoaderHooksTest.class.getClassLoader());
        }
    }

    private final AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder()
            .detectAll(false).detectThreadContextClassLoaderLeak(true).build());
    private final ClassLoader original = Thread.currentThread().getContextClassLoader();
    private final ExecutorService pool = Executors.newFixedThreadPool(1);

    @BeforeEach
    void install() {
        AsyncTestContext.install(context, 0);
    }

    @AfterEach
    void uninstall() {
        AsyncTestContext.uninstall();
        Thread.currentThread().setContextClassLoader(original);
        pool.shutdownNow();
    }

    private List<Violation> findings() {
        ThreadContextClassLoaderLeakDetector detector = context.threadContextClassLoaderLeakDetector;
        assertNotNull(detector, "enabled");
        return detector.analyze().structuredViolations;
    }

    private Violation theFinding() {
        assertEquals(1, findings().size(), findings()::toString);
        return findings().get(0);
    }

    /** What a woven {@code Thread.currentThread().setContextClassLoader(loader)} does. */
    private static Object leave(ClassLoader loader) {
        AgentThreadHooks.threadSetContextClassLoader(Thread.currentThread(), loader);
        return loader;
    }

    private static void runOn(Executor executor, java.util.function.Supplier<Object> task) throws Exception {
        AgentConcurrencyUtilHooks.supplyAsync(task, executor).get(10, TimeUnit.SECONDS);
    }

    @Test
    void aPooledTaskThatLeavesItsLoaderIsReportedWithTheCall() throws Exception {
        runOn(pool, () -> leave(new PluginLoader()));

        Violation v = theFinding();
        assertEquals("A task (lambda in AgentContextClassLoaderHooksTest)", v.attributes().get("task"));
        assertTrue(v.message().contains("since AgentContextClassLoaderHooksTest.leave("), v::message);
        assertEquals("AgentContextClassLoaderHooksTest$PluginLoader 'reports'", v.attributes().get("after"));
    }

    @Test
    void everyWayToHandATaskOverIsWatched() throws Exception {
        Runnable leaving = () -> leave(new PluginLoader());
        AgentConcurrencyUtilHooks.execute(pool, leaving);
        AgentConcurrencyUtilHooks.submit(pool, leaving).get(10, TimeUnit.SECONDS);
        AgentConcurrencyUtilHooks.submit(pool, () -> leave(new PluginLoader())).get(10, TimeUnit.SECONDS);
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));

        assertEquals(3L, findings().stream().mapToLong(v -> (Long) v.attributes().get("times")).sum(), findings()::toString);
    }

    @Test
    void aTaskThatPutsItBackIsSilent() throws Exception {
        runOn(pool, () -> {
            ClassLoader before = Thread.currentThread().getContextClassLoader();
            leave(new PluginLoader());
            try {
                return "worked";
            } finally {
                leave(before);
            }
        });

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aTaskThatThrowsIsJudgedToo() {
        assertThrows(ExecutionException.class, () -> runOn(pool, () -> {
            leave(new PluginLoader());
            throw new IllegalStateException("half way");
        }));

        assertEquals(1, findings().size(), findings()::toString);
    }

    @Test
    void aThreadOfItsOwnTakesItsLoaderWithIt() throws Exception {
        for (ExecutorService own : List.of(Executors.newThreadPerTaskExecutor(Thread::new),
                Executors.newVirtualThreadPerTaskExecutor())) {
            try (own) {
                runOn(own, () -> leave(new PluginLoader()));
                runOn(own, () -> "another");
            }
        }
        runOn(task -> new Thread(task).start(), () -> leave(new PluginLoader()));

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aPoolThatPutsItBackIsSilentAndOneThatDoesNotIsReported() throws Exception {
        ClassLoader own = original;
        class Tidy extends ThreadPoolExecutor {
            private final boolean tidies;

            Tidy(boolean tidies) {
                super(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
                this.tidies = tidies;
            }

            @Override
            protected void afterExecute(Runnable task, Throwable thrown) {
                if (tidies) {
                    Thread.currentThread().setContextClassLoader(own);
                }
            }
        }
        try (Tidy tidy = new Tidy(true); Tidy untidy = new Tidy(false)) {
            runOn(tidy, () -> leave(new PluginLoader()));
            runOn(tidy, () -> "another");
            assertTrue(findings().isEmpty(), findings()::toString);

            runOn(untidy, () -> leave(new PluginLoader()));
            assertTrue(findings().isEmpty(), "nothing ran after it: " + findings());
            runOn(untidy, () -> "another");
            assertEquals(1L, theFinding().attributes().get("times"));
        }
    }

    /** Asked directly: a task that left its loader on the common pool would leave it for the rest of this JVM. */
    @Test
    void onlyAPoolOfItsOwnIsKnownToGoOnWithTheThreadAsItIs() {
        assertFalse(AgentContextHooks.reusesItsThreads(ForkJoinPool.commonPool()), "it clears the setting itself on JDK 25");
        assertFalse(AgentContextHooks.reusesItsThreads(null));
        try (ForkJoinPool own = new ForkJoinPool(1); ExecutorService wrapped = Executors.newSingleThreadExecutor()) {
            assertTrue(AgentContextHooks.reusesItsThreads(own));
            assertTrue(AgentContextHooks.reusesItsThreads(wrapped), "judged by the pool behind the wrapper");
        }
    }

    @Test
    void aRepeatedTaskIsWatched() throws Exception {
        try (ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1)) {
            java.util.concurrent.CountDownLatch ran = new java.util.concurrent.CountDownLatch(2);
            var repeated = AgentConcurrencyUtilHooks.scheduleAtFixedRate(scheduler, () -> {
                leave(new PluginLoader());
                ran.countDown();
            }, 0, 1, TimeUnit.MILLISECONDS);
            assertTrue(ran.await(10, TimeUnit.SECONDS));
            repeated.cancel(false);
        }

        assertTrue((Long) theFinding().attributes().get("times") >= 2, findings()::toString);
    }

    @Test
    void theTestBodyIsATaskWithoutAnyAgent() {
        Thread.currentThread().setContextClassLoader(new PluginLoader());
        assertTrue(findings().isEmpty(), "the body is still running: " + findings());
        AsyncTestContext.uninstall();

        assertEquals("The test body", theFinding().attributes().get("task"));
    }

    @Test
    void aBodyThatPutsItBackIsSilentAndSoIsASecondUninstall() {
        Thread.currentThread().setContextClassLoader(new PluginLoader());
        Thread.currentThread().setContextClassLoader(original);
        AsyncTestContext.uninstall();
        Thread.currentThread().setContextClassLoader(new PluginLoader());
        AsyncTestContext.uninstall();

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aTaskBegunInTheBodyAndNeverEndedEndsWithIt() {
        AsyncTestContext.threadContextClassLoaderLeakDetector().recordTaskStart();
        leave(new PluginLoader());
        AsyncTestContext.uninstall();
        assertEquals("A task", theFinding().attributes().get("task"));

        AsyncTestContext.install(context, 0);
        AsyncTestContext.uninstall();
        assertEquals(1, findings().size(), "nothing was left open: " + findings());
    }

    @Test
    void aLoaderGivenToAThreadThatHasNotStartedIsOnlySet() throws Exception {
        ClassLoader loader = new PluginLoader();
        try (ExecutorService made = Executors.newFixedThreadPool(1, task -> {
            Thread thread = new Thread(task);
            AgentThreadHooks.threadSetContextClassLoader(thread, loader);
            return thread;
        })) {
            runOn(made, () -> {
                assertEquals(loader, Thread.currentThread().getContextClassLoader());
                return "first";
            });
            runOn(made, () -> "second");
        }

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    /** The one thread of {@link #pool}, asked for without the agent. */
    private Thread pooledThread() throws Exception {
        return pool.submit(Thread::currentThread).get(10, TimeUnit.SECONDS);
    }

    @Test
    void aLoaderSetOnAPooledThreadFromOutsideIsReportedOnceATaskBeginsWithIt() throws Exception {
        Thread pooled = pooledThread();
        AgentThreadHooks.threadSetContextClassLoader(pooled, new PluginLoader());
        assertTrue(findings().isEmpty(), "nothing ran with it yet: " + findings());

        runOn(pool, () -> "first");
        runOn(pool, () -> "second");

        Violation v = theFinding();
        assertEquals(2L, v.attributes().get("times"));
        assertEquals(pooled.getName(), v.attributes().get("thread"));
        assertEquals(Thread.currentThread().getName(), v.attributes().get("setBy"));
        assertEquals("AgentContextClassLoaderHooksTest$PluginLoader 'reports'", v.attributes().get("after"));
        assertTrue(v.message().contains("AgentContextClassLoaderHooksTest.aLoaderSetOnAPooledThread"), v::message);
    }

    @Test
    void theTaskItFellIntoIsNotBlamed() throws Exception {
        Thread pooled = pooledThread();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch set = new CountDownLatch(1);
        Callable<Object> waiting = () -> {
            running.countDown();
            return set.await(10, TimeUnit.SECONDS);
        };
        var task = AgentConcurrencyUtilHooks.submit(pool, waiting);
        assertTrue(running.await(10, TimeUnit.SECONDS));
        AgentThreadHooks.threadSetContextClassLoader(pooled, new PluginLoader());
        set.countDown();
        assertEquals(true, task.get(10, TimeUnit.SECONDS));
        pool.submit(() -> { }).get(10, TimeUnit.SECONDS); // the wrapper around the task has ended
        assertTrue(findings().isEmpty(), "the task changed nothing: " + findings());

        runOn(pool, () -> "next");
        assertEquals(Thread.currentThread().getName(), theFinding().attributes().get("setBy"));
    }

    @Test
    void oneThatIsPutBackFromOutsideBeforeTheNextTaskIsSilent() throws Exception {
        Thread pooled = pooledThread();
        ClassLoader before = pooled.getContextClassLoader();
        AgentThreadHooks.threadSetContextClassLoader(pooled, new PluginLoader());
        AgentThreadHooks.threadSetContextClassLoader(pooled, new PluginLoader());
        AgentThreadHooks.threadSetContextClassLoader(pooled, before);
        runOn(pool, () -> "next");

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aTaskThatThenSetsItsOwnIsJudgedOnThat() throws Exception {
        ClassLoader shared = new PluginLoader();
        AgentThreadHooks.threadSetContextClassLoader(pooledThread(), shared);
        runOn(pool, () -> leave(original));
        runOn(pool, () -> leave(shared));

        List<Object> tasks = findings().stream().map(v -> v.attributes().get("task")).toList();
        assertEquals(3, tasks.size(), "the call from outside, and each of the two tasks: " + findings());
        assertEquals(1L, findings().stream().filter(v -> v.attributes().containsKey("setBy")).count(), findings()::toString);
    }
}
