package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.DiscardedTaskFutureDetector;
import se.deversity.asynctest.diagnostics.IssueSeverity;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Test for ReportRenderer.
 *
 * ========================================================================
 * DETECTOR: DiscardedTaskFutureDetector (DetectorType.DISCARDED_TASK_FUTURE)
 * ========================================================================
 *
 * When a ThreadPoolExecutor and its queue are full, DiscardPolicy drops the
 * task and returns. submit() hands back a future all the same, and nothing
 * will ever complete it.
 *
 * THE BUG:
 *   - ReportRenderer.discarding: new ThreadPoolExecutor.DiscardPolicy()
 *
 * THE FIX:
 *   - ReportRenderer.callerRuns: new ThreadPoolExecutor.CallerRunsPolicy()
 */
class ReportRendererTest {

    private static ReportRenderer.Probe recording(DiscardedTaskFutureDetector d) {
        return (pool, report) -> d.recordSubmitted(pool, report, "reports");
    }

    // -----------------------------------------------------------------------
    // Part 1: with room in the queue the buggy pool works.
    // -----------------------------------------------------------------------

    @Test
    void discarding_passesWithoutABurst() throws Exception {
        try (var renderer = ReportRenderer.discarding(1, 4, ReportRenderer.Probe.NONE)) {
            assertEquals("march", renderer.render(() -> "march").get(5, TimeUnit.SECONDS));
        }
    }

    // -----------------------------------------------------------------------
    // Part 2: the bug. One report renders, one waits, and the third is dropped.
    // -----------------------------------------------------------------------

    @Test
    void discarding_leavesTheThirdReportIncomplete() throws Exception {
        var detector = new DiscardedTaskFutureDetector();
        var gate = new CountDownLatch(1);
        Future<String> third;
        try (var renderer = ReportRenderer.discarding(1, 1, recording(detector))) {
            renderer.render(() -> {
                gate.await();
                return "january";
            });
            renderer.render(() -> "february");
            third = renderer.render(() -> "march");
            detector.recordWait(third);
            assertThrows(TimeoutException.class, () -> third.get(50, TimeUnit.MILLISECONDS));
            gate.countDown();
        }

        assertFalse(third.isDone(), "the pool has ended and the report never came");
        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("waitOnDiscardedTask", v.attributes().get("issue"));
        assertEquals(IssueSeverity.HIGH, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 3: under the runner. failOn = MEDIUM fails the test on a finding,
    // so switching renderer() to discarding turns it red.
    // -----------------------------------------------------------------------

    private static ReportRenderer renderer(ReportRenderer.Probe probe) {
        return ReportRenderer.callerRuns(1, 1, probe);
    }

    @AsyncTest(threads = 4, invocations = 5, timeoutMs = 60_000,
               includes = {DetectorType.DISCARDED_TASK_FUTURE}, failOn = FailOn.MEDIUM)
    void aBurstUnderTheRunner() throws Exception {
        var detector = AsyncTestContext.discardedTaskFutureDetector();
        var gate = new CountDownLatch(1);
        try (var renderer = renderer(recording(detector))) {
            renderer.render(() -> {
                gate.await();
                return "january";
            });
            renderer.render(() -> "february");
            renderer.render(() -> "march");
            gate.countDown();
        }
    }
}
