package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.UnreachableMaxPoolSizeDetector;

import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Test for OrderPool.
 *
 * ========================================================================
 * DETECTOR: UnreachableMaxPoolSizeDetector
 *           (DetectorType.UNREACHABLE_MAX_POOL_SIZE)
 * ========================================================================
 *
 * ThreadPoolExecutor fills its core threads, then its queue, and only then
 * starts more threads. An unbounded queue never fills.
 *
 * THE BUG:
 *   - OrderPool.unbounded: new LinkedBlockingQueue<>()
 *
 * THE FIX:
 *   - OrderPool.bounded: new ArrayBlockingQueue<>(2)
 */
class OrderPoolTest {

    /** Hands the pool five orders that all wait for each other; returns how many threads it has then. */
    private static int threadsUnderLoad(OrderPool orders) throws InterruptedException {
        var gate = new CountDownLatch(1);
        var first = new CountDownLatch(1);
        Runnable order = () -> {
            first.countDown();
            try {
                gate.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        try (orders) {
            orders.handle(order);
            first.await();
            for (int i = 0; i < 4; i++) {
                orders.handle(order);
            }
            int threads = orders.threads();
            gate.countDown();
            return threads;
        }
    }

    // -----------------------------------------------------------------------
    // Part 1: the bug. Four orders wait for one thread.
    // -----------------------------------------------------------------------

    @Test
    void unbounded_staysAtOneThread() throws InterruptedException {
        var detector = new UnreachableMaxPoolSizeDetector();

        assertEquals(1, threadsUnderLoad(
                OrderPool.unbounded(pool -> detector.recordTaskSubmitted(pool, "orders"))));
        var v = detector.analyze().structuredViolations.get(0);
        assertEquals(4, v.attributes().get("longestBacklog"));
        assertEquals(IssueSeverity.MEDIUM, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 2: the fix. Two orders wait, and the pool grows for the others.
    // -----------------------------------------------------------------------

    @Test
    void bounded_grows() throws InterruptedException {
        assertEquals(3, threadsUnderLoad(OrderPool.bounded(OrderPool.Probe.NONE)));
    }

    // -----------------------------------------------------------------------
    // Part 3: under the runner. failOn = MEDIUM fails the test on a finding,
    // so switching orders() to unbounded turns it red.
    // -----------------------------------------------------------------------

    private static OrderPool orders(OrderPool.Probe probe) {
        return OrderPool.bounded(probe);
    }

    @AsyncTest(threads = 4, invocations = 5, timeoutMs = 60_000,
               includes = {DetectorType.UNREACHABLE_MAX_POOL_SIZE}, failOn = FailOn.MEDIUM)
    void loadUnderTheRunner() throws InterruptedException {
        var detector = AsyncTestContext.unreachableMaxPoolSizeDetector();
        threadsUnderLoad(orders(pool -> detector.recordTaskSubmitted(pool, "orders")));
    }
}
