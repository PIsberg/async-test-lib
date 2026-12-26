package se.deversity.asynctest.example;

import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Demonstrates the InterruptSwallowingDetector (Phase 12).
 *
 * THE BUG: A task runner catches InterruptedException but neither restores
 * the interrupt flag nor rethrows. Upper-level code (e.g., an executor
 * shutdown handler) can no longer observe the interrupted state, so the
 * thread ignores the cancellation signal and keeps running.
 *
 * WHY @Test PASSES: Single-threaded execution never triggers the interrupt
 * path so the swallowing code is never exercised. All assertions pass.
 *
 * WHY @AsyncTest DETECTS THE BUG: The detector records every
 * catch block that does not restore the flag and reports the offending
 * thread and location.
 */
class InterruptSwallowingTest {

    /** Buggy service: swallows InterruptedException silently. */
    static class TaskRunner {
        void runWithSleep(long ms) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                // BUG: interrupt flag is NOT restored and exception is NOT rethrown
                // Callers can no longer detect that this thread was interrupted.
            }
        }

        /** Fixed version: restores the interrupt flag before returning. */
        void runWithSleepFixed(long ms) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // Fix: restore the flag
            }
        }
    }

    // =========================================================================
    // Part 1: @Test — passes, gives false confidence
    // =========================================================================

    @Test
    void part1_runnerCompletes_singleThread() {
        TaskRunner runner = new TaskRunner();
        // Single-thread: no interruption occurs, so the buggy path is never hit.
        assertDoesNotThrow(() -> runner.runWithSleep(1));
    }

    // =========================================================================
    // Part 2: @AsyncTest, where the detector reports the bug
    // =========================================================================

    /**
     * Each worker is interrupted before it runs the task, as an executor's shutdownNow() would do.
     * The sleep throws, the catch block swallows the interrupt, and the flag is gone when the task
     * returns. That is what the test records.
     */
    @Disabled("Remove @Disabled to see the bug reported by InterruptSwallowingDetector")
    @AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
            includes = DetectorType.INTERRUPT_SWALLOWING)
    void part2_detectsInterruptSwallowing() {
        Thread worker = Thread.currentThread();
        worker.interrupt();
        new TaskRunner().runWithSleep(10);
        AsyncTestContext.interruptSwallowingDetector()
                .recordCatch(worker, "TaskRunner.runWithSleep", worker.isInterrupted());
    }

    // =========================================================================
    // Part 3: Fixed — properly restores the interrupt flag
    // =========================================================================

    @Test
    void part3_fixed_restoresInterruptFlag() {
        TaskRunner runner = new TaskRunner();
        Thread worker = new Thread(() -> runner.runWithSleepFixed(1));
        worker.start();
        worker.interrupt();
        try { worker.join(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        // After join, the thread should have finished (the interrupt was handled properly)
        assertFalse(worker.isAlive(), "Worker thread should have completed");
    }

    /** The same run on the fixed code, with the same detector listening: no finding. */
    @AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
            includes = DetectorType.INTERRUPT_SWALLOWING)
    void part3_fixed_restoresInterruptFlag_concurrent() {
        Thread worker = Thread.currentThread();
        worker.interrupt();
        new TaskRunner().runWithSleepFixed(10);
        boolean restored = Thread.interrupted(); // reads the flag and clears it, so it ends with the test body
        AsyncTestContext.interruptSwallowingDetector()
                .recordCatch(worker, "TaskRunner.runWithSleepFixed", restored);
    }
}
