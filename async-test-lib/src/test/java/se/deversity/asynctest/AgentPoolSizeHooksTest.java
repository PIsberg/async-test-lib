package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hooks that feed {@code UNREACHABLE_MAX_POOL_SIZE} (#2234), each alone: one task holds the
 * pool's only thread, and the hook under test hands it the next.
 */
class AgentPoolSizeHooksTest {

    private final CountDownLatch gate = new CountDownLatch(1);
    private final Runnable task = () -> {
        try {
            gate.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    };

    @BeforeEach
    void install() {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder()
                .includes(new DetectorType[] {DetectorType.UNREACHABLE_MAX_POOL_SIZE}).build()));
    }

    @AfterEach
    void uninstall() {
        gate.countDown();
        AsyncTestContext.uninstall();
    }

    private List<Violation> findingsAfter(ThreadPoolExecutor pool, Consumer<ThreadPoolExecutor> hook)
            throws InterruptedException {
        try {
            CountDownLatch running = new CountDownLatch(1);
            pool.execute(() -> {
                running.countDown();
                task.run();
            });
            running.await();
            hook.accept(pool);
            return AsyncTestContext.unreachableMaxPoolSizeDetector().analyze().structuredViolations;
        } finally {
            gate.countDown();
            pool.shutdownNow();
        }
    }

    private static ThreadPoolExecutor oneToFour(BlockingQueue<Runnable> queue) {
        return new ThreadPoolExecutor(1, 4, 1, TimeUnit.SECONDS, queue);
    }

    private void assertReported(Consumer<ThreadPoolExecutor> hook) throws InterruptedException {
        List<Violation> found = findingsAfter(oneToFour(new LinkedBlockingQueue<>()), hook);
        assertEquals(1, found.size(), found::toString);
        assertEquals(1, found.get(0).attributes().get("longestBacklog"));
    }

    @Test
    void execute() throws InterruptedException {
        assertReported(pool -> AgentConcurrencyUtilHooks.execute(pool, task));
    }

    @Test
    void executeOnASubclassWithHooksOfItsOwn() throws InterruptedException {
        ThreadPoolExecutor counting = new ThreadPoolExecutor(1, 4, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>()) {
            @Override
            protected void beforeExecute(Thread thread, Runnable command) {
                super.beforeExecute(thread, command);
            }
        };
        assertEquals(1, findingsAfter(counting, pool -> AgentConcurrencyUtilHooks.execute(pool, task)).size());
    }

    @Test
    void submit() throws InterruptedException {
        assertReported(pool -> AgentConcurrencyUtilHooks.submit(pool, task));
    }

    @Test
    void runAsync() throws InterruptedException {
        assertReported(pool -> AgentConcurrencyUtilHooks.runAsync(task, pool));
    }

    @Test
    void aPoolWhoseQueueFillsIsSilent() throws InterruptedException {
        List<Violation> found = findingsAfter(oneToFour(new ArrayBlockingQueue<>(1)), pool -> {
            AgentConcurrencyUtilHooks.execute(pool, task);
            AgentConcurrencyUtilHooks.submit(pool, task);
            AgentConcurrencyUtilHooks.runAsync(task, pool);
        });
        assertTrue(found.isEmpty(), found::toString);
    }
}
