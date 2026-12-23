package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A pool whose unbounded queue keeps it at its core size, and the pools that work as meant (#2234). */
class UnreachableMaxPoolSizeDetectorTest {

    private final UnreachableMaxPoolSizeDetector detector = new UnreachableMaxPoolSizeDetector();
    private final CountDownLatch gate = new CountDownLatch(1);
    private final List<ThreadPoolExecutor> pools = new ArrayList<>();

    @AfterEach
    void stopPools() {
        gate.countDown();
        pools.forEach(ThreadPoolExecutor::shutdownNow);
    }

    private ThreadPoolExecutor pool(int core, int max, BlockingQueue<Runnable> queue) {
        return kept(new ThreadPoolExecutor(core, max, 1, TimeUnit.SECONDS, queue));
    }

    private ThreadPoolExecutor kept(ThreadPoolExecutor pool) {
        pools.add(pool);
        return pool;
    }

    private void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Hands {@code pool} {@code busy} tasks that hold their threads, then {@code more}, recording each. */
    private void load(ThreadPoolExecutor pool, int busy, int more) throws InterruptedException {
        CountDownLatch running = new CountDownLatch(busy);
        for (int i = 0; i < busy; i++) {
            pool.execute(() -> {
                running.countDown();
                await(gate);
            });
            detector.recordTaskSubmitted(pool, "orders");
        }
        running.await();
        for (int i = 0; i < more; i++) {
            pool.execute(() -> await(gate));
            detector.recordTaskSubmitted(pool, "orders");
        }
    }

    private List<Violation> findings() {
        return detector.analyze().structuredViolations;
    }

    @Test
    void tasksWaitingAtTheCoreSizeAreReported() throws InterruptedException {
        ThreadPoolExecutor pool = pool(2, 8, new LinkedBlockingQueue<>());
        load(pool, 2, 5);

        assertEquals(2, pool.getPoolSize(), "premise: five tasks wait and the pool stays at two threads");
        assertEquals(1, findings().size(), findings()::toString);
        Violation v = findings().get(0);
        assertEquals(IssueSeverity.MEDIUM, v.severity());
        assertEquals("orders", v.attributes().get("pool"));
        assertEquals(2, v.attributes().get("threads"));
        assertEquals(8, v.attributes().get("maximumPoolSize"));
        assertEquals(5, v.attributes().get("longestBacklog"));
        assertTrue(detector.analyze().toString().contains("ArrayBlockingQueue"), "the report names the fix");
    }

    @Test
    void aCoreSizeOfZeroRunsOneThread() throws InterruptedException {
        ThreadPoolExecutor pool = pool(0, 8, new LinkedBlockingQueue<>());
        load(pool, 1, 1);

        assertEquals(1, pool.getPoolSize(), "premise: one thread, not eight");
        assertEquals(1, findings().get(0).attributes().get("threads"));
    }

    @Test
    void everyUnboundedQueueCounts() throws InterruptedException {
        load(pool(1, 2, new PriorityBlockingQueue<>(4, (a, b) -> 0)), 1, 1);

        assertEquals(1, findings().size(), findings()::toString);
    }

    @Test
    void aPoolThatCanGrowIsSilent() throws InterruptedException {
        ThreadPoolExecutor pool = pool(1, 3, new ArrayBlockingQueue<>(1));
        load(pool, 1, 3);

        assertEquals(3, pool.getPoolSize(), "premise: a full queue made the pool grow");
        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aFixedPoolIsSilent() throws InterruptedException {
        load(pool(2, 2, new LinkedBlockingQueue<>()), 2, 4);

        assertTrue(findings().isEmpty(), "nobody asked this pool to grow: " + findings());
    }

    @Test
    void thePoolWithoutABacklogIsSilent() throws InterruptedException {
        load(pool(4, 8, new LinkedBlockingQueue<>()), 3, 0);

        assertTrue(findings().isEmpty(), "no task waited: " + findings());
    }

    @Test
    void aPoolThatHasBeenLargerIsSilent() throws InterruptedException {
        ThreadPoolExecutor pool = pool(3, 8, new LinkedBlockingQueue<>());
        load(pool, 3, 0);
        pool.setCorePoolSize(2);
        load(pool, 0, 2);

        assertTrue(findings().isEmpty(), "its size is managed while it runs: " + findings());
    }

    @Test
    void aScheduledPoolIsSilent() throws InterruptedException {
        load(kept(new ScheduledThreadPoolExecutor(1)), 1, 3);

        assertTrue(findings().isEmpty(), "its maximum is documented to have no effect: " + findings());
    }

    @Test
    void aQueueOfTheUsersOwnIsNotJudged() throws InterruptedException {
        // As Tomcat's TaskQueue: it may refuse a task on purpose to make the pool grow.
        class GrowingQueue extends LinkedBlockingQueue<Runnable> {
            private static final long serialVersionUID = 1L;
        }
        load(pool(1, 4, new GrowingQueue()), 1, 2);

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void nullsAndACleanReport() {
        detector.recordTaskSubmitted(null, null);

        assertFalse(detector.analyze().hasIssues());
        assertFalse(detector.analyze().toString().isBlank());
    }
}
