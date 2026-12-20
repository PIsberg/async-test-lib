package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.BlockingCleanerActionDetector;
import se.deversity.asynctest.diagnostics.IssueSeverity;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Test for Page.
 *
 * ========================================================================
 * DETECTOR: BlockingCleanerActionDetector
 *           (DetectorType.BLOCKING_CLEANER_ACTION)
 * ========================================================================
 *
 * A Cleaner runs its actions one after another on one thread. An action that
 * waits keeps every other one waiting.
 *
 * THE BUG:
 *   - Page.freedAfterTheFlush: the action awaits the flush
 *
 * THE FIX:
 *   - Page.freedAtOnce: the action frees; close() awaits the flush
 */
class PageTest {

    /** Collects garbage until {@code done}, since only then does a Cleaner run an action by itself. */
    private static void collectUntil(CountDownLatch done) throws InterruptedException {
        for (int i = 0; i < 500 && done.getCount() > 0; i++) {
            System.gc();
            done.await(20, TimeUnit.MILLISECONDS);
        }
        assertEquals(0, done.getCount(), "the dropped page was collected");
    }

    // -----------------------------------------------------------------------
    // Part 1: the bug. A dropped page waits for its flush on the Cleaner.
    // -----------------------------------------------------------------------

    @Test
    void freedAfterTheFlush_blocksTheCleaner() throws InterruptedException {
        var detector = new BlockingCleanerActionDetector();
        var flushed = new CountDownLatch(1);
        var waiting = new CountDownLatch(1);
        var freed = new CountDownLatch(1);
        Page.freedAfterTheFlush(flushed, freed::countDown, operation -> {
            detector.recordBlockingCall(operation);
            waiting.countDown();
        });
        collectUntil(waiting);
        assertEquals(1, freed.getCount(), "still waiting for the flush, and so is every other page");
        flushed.countDown();
        freed.await();

        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("CountDownLatch.await", v.attributes().get("operation"));
        assertEquals(IssueSeverity.MEDIUM, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 2: close() may wait. Only its caller does.
    // -----------------------------------------------------------------------

    @Test
    void close_waitsOnTheOwnersThread() throws InterruptedException {
        var detector = new BlockingCleanerActionDetector();
        var freed = new CountDownLatch(1);
        Page.freedAfterTheFlush(new CountDownLatch(0), freed::countDown, detector::recordBlockingCall).close();

        assertEquals(0, freed.getCount());
        assertFalse(detector.analyze().hasIssues());
    }

    // -----------------------------------------------------------------------
    // Part 3: under the runner. failOn = MEDIUM fails the test on a finding,
    // so switching page() to freedAfterTheFlush turns it red.
    // -----------------------------------------------------------------------

    private static Page page(CountDownLatch flushed, Runnable free, Page.Probe probe) {
        return Page.freedAtOnce(flushed, free);
    }

    @AsyncTest(threads = 2, invocations = 3, timeoutMs = 60_000,
               includes = {DetectorType.BLOCKING_CLEANER_ACTION}, failOn = FailOn.MEDIUM)
    void droppedPagesUnderTheRunner() throws InterruptedException {
        var detector = AsyncTestContext.blockingCleanerActionDetector();
        var freed = new CountDownLatch(1);
        page(new CountDownLatch(0), freed::countDown, detector::recordBlockingCall);
        collectUntil(freed);
    }
}
