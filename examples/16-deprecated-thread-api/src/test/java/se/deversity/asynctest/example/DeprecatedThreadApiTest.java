package se.deversity.asynctest.example;

import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Demonstrates the DeprecatedThreadApiDetector (Phase 12).
 *
 * THE BUG: A thread manager uses Thread.stop() to forcibly terminate
 * a worker. Thread.stop() throws ThreadDeath into the target thread
 * at an arbitrary point, releasing all monitors it holds — leaving
 * any shared state it was updating in an inconsistent state. This API
 * was deprecated in Java 1.2 and its implementation removed in Java 20.
 *
 * WHY @Test PASSES: The single-threaded test just exercises the control
 * flow path; it does not verify thread safety of shared state.
 *
 * WHY @AsyncTest DETECTS THE BUG: The detector records any
 * call to Thread.stop/suspend/resume/destroy and reports it immediately.
 */
@SuppressWarnings("deprecation")
class DeprecatedThreadApiTest {

    static class WorkerManager {
        private Thread worker;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);

        void startWorker() {
            cancelled.set(false);
            worker = new Thread(() -> {
                while (!cancelled.get()) {
                    try { Thread.sleep(10); } catch (InterruptedException e) { break; }
                }
            });
            worker.start();
        }

        // Buggy: uses Thread.stop()
        void forceStop() {
            if (worker != null) {
                worker.stop(); // DANGEROUS — removed in Java 20
            }
        }

        // Fixed: cooperative cancellation via volatile flag + interrupt
        void cancelGracefully() throws InterruptedException {
            if (worker != null) {
                cancelled.set(true);
                worker.interrupt();
                worker.join(500);
            }
        }
    }

    // =========================================================================
    // Part 1: @Test — passes, gives false confidence
    // =========================================================================

    @Test
    void part1_workerStarted_singleThread() throws Exception {
        WorkerManager mgr = new WorkerManager();
        mgr.startWorker();
        assertNotNull(mgr.worker);
        mgr.cancelGracefully(); // use the safe path in @Test
    }

    // =========================================================================
    // Part 2: @AsyncTest, where the detector reports the bug
    // =========================================================================

    /**
     * Each worker starts a thread and stops it by force. The JDK refuses since Java 20, so the thread
     * runs on: the test ends it the safe way afterwards.
     */
    @Disabled("Remove @Disabled to see the bug reported by DeprecatedThreadApiDetector")
    @AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
            includes = DetectorType.DEPRECATED_THREAD_API)
    void part2_detectsDeprecatedApi() throws Exception {
        WorkerManager mgr = new WorkerManager();
        mgr.startWorker();
        AsyncTestContext.deprecatedThreadApiDetector()
                .recordApiUse("Thread.stop", Thread.currentThread());
        try {
            mgr.forceStop();
        } catch (UnsupportedOperationException | NoSuchMethodError refused) {
            // Thread.stop() throws since Java 20, and later JDKs no longer have the method. An
            // exception that left the body would fail the run before the detector's report.
        } finally {
            mgr.cancelGracefully();
        }
    }

    // =========================================================================
    // Part 3: Fixed — cooperative cancellation
    // =========================================================================

    @Test
    void part3_fixed_cooperativeCancellation() throws Exception {
        WorkerManager mgr = new WorkerManager();
        mgr.startWorker();
        mgr.cancelGracefully();
        assertFalse(mgr.worker.isAlive(), "Worker should have stopped gracefully");
    }
}
