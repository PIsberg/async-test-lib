package se.deversity.asynctest.example;

import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Demonstrates the UncaughtExceptionHandlerDetector (Phase 12).
 *
 * THE BUG: A background worker thread throws an uncaught exception but
 * has no UncaughtExceptionHandler installed. The exception is routed to
 * the default ThreadGroup handler (stderr print) and the submitting code
 * has no way to detect that the task failed. The thread pool silently
 * creates a new replacement thread and work continues as if nothing
 * happened.
 *
 * WHY @Test PASSES: The test waits on join() — but join() returns when
 * the thread terminates regardless of whether it threw. The test does
 * not check whether the work completed successfully.
 *
 * WHY @AsyncTest DETECTS THE BUG: The detector records the
 * absence of a custom handler and flags the combination of "no handler"
 * + "exception thrown".
 */
class UncaughtExceptionHandlerTest {

    static class OrderProcessor {
        Thread processAsync(int orderId) {
            // Buggy: no UncaughtExceptionHandler set
            Thread t = new Thread(() -> {
                if (orderId < 0) {
                    throw new IllegalArgumentException("Invalid order: " + orderId);
                }
                // process...
            });
            t.start();
            return t;
        }

        Thread processAsyncFixed(int orderId, AtomicReference<Throwable> errorCapture) {
            Thread t = new Thread(() -> {
                if (orderId < 0) {
                    throw new IllegalArgumentException("Invalid order: " + orderId);
                }
            });
            // Fixed: install a handler that captures the exception for the submitter
            t.setUncaughtExceptionHandler((th, ex) -> errorCapture.set(ex));
            t.start();
            return t;
        }
    }

    // =========================================================================
    // Part 1: @Test — passes, gives false confidence
    // =========================================================================

    @Test
    void part1_processOrder_singleThread() throws Exception {
        OrderProcessor proc = new OrderProcessor();
        Thread worker = proc.processAsync(42); // valid order
        worker.join(1000);
        assertFalse(worker.isAlive());
        // @Test doesn't detect that a negative orderId would throw silently
    }

    // =========================================================================
    // Part 2: @AsyncTest, where the detector reports the bug
    // =========================================================================

    /**
     * Each worker starts a thread that throws, and waits for its end. The runner sees the thread die, so
     * nothing has to be recorded by hand.
     */
    @Disabled("Remove @Disabled to see the bug reported by UncaughtExceptionHandlerDetector")
    @AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
            includes = DetectorType.UNCAUGHT_EXCEPTION_HANDLER)
    void part2_detectsMissingHandler() throws Exception {
        new OrderProcessor().processAsync(-1).join(1000);
    }

    // =========================================================================
    // Part 3: Fixed — UncaughtExceptionHandler captures failures
    // =========================================================================

    @Test
    void part3_fixed_handlerCapturesException() throws Exception {
        OrderProcessor proc = new OrderProcessor();
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread worker = proc.processAsyncFixed(-1, error); // invalid order
        worker.join(1000);
        assertNotNull(error.get(), "Exception should have been captured by the handler");
        assertInstanceOf(IllegalArgumentException.class, error.get());
        assertTrue(error.get().getMessage().contains("-1"));
    }

    /** The same run on the fixed code, with the same detector listening: no finding. */
    @AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
            includes = DetectorType.UNCAUGHT_EXCEPTION_HANDLER)
    void part3_fixed_handlerCapturesException_concurrent() throws Exception {
        AtomicReference<Throwable> error = new AtomicReference<>();
        new OrderProcessor().processAsyncFixed(-1, error).join(1000);
        assertInstanceOf(IllegalArgumentException.class, error.get());
    }
}
