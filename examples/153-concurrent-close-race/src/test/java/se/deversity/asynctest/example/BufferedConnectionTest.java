package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.ConcurrentCloseRaceDetector;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.example.service.BufferedConnection;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test for BufferedConnection.
 *
 * ========================================================================
 * DETECTOR: ConcurrentCloseRaceDetector
 *           (DetectorType.CONCURRENT_CLOSE_RACE)
 * ========================================================================
 *
 * A connection that returns its buffer to a pool on close() has to make
 * that close happen once, and not under a read. A plain boolean does
 * neither: two closers both read it as false and both free the buffer,
 * and a reader that passed the check is still reading when another
 * thread frees the buffer under it. Nothing throws. The pool hands the
 * buffer to two owners, and their bytes interleave somewhere far away.
 *
 * The probe in BufferedConnection marks where an operation and the
 * teardown begin and end; this test forwards those marks to the
 * detector, which reports any two that overlapped on different threads.
 *
 * THE BUG:
 *   - close() guarded by a plain boolean, with no lock shared with read()
 *
 * THE FIX:
 *   - one AtomicBoolean.compareAndSet decides who tears down, and the
 *     teardown takes the write lock of a lock every read holds for reading
 */
class BufferedConnectionTest {

    private static final java.util.Set<Object> TORN_DOWN_TWICE = java.util.Set.of("concurrentClose", "doubleClose");

    /** Forwards the connection's probe to the detector, and lines two closers up after their checks. */
    private static class Recording implements BufferedConnection.Probe {
        private final ConcurrentCloseRaceDetector detector;
        private final CountDownLatch closersChecked = new CountDownLatch(2);

        Recording(ConcurrentCloseRaceDetector detector) {
            this.detector = detector;
        }

        @Override public void operationStarted(Object c, String operation) { detector.recordOperationStart(c, operation); }
        @Override public void operationEnded(Object c) { detector.recordOperationEnd(c); }
        @Override public void teardownStarted(Object c) { detector.recordCloseStart(c); }
        @Override public void teardownEnded(Object c) { detector.recordCloseEnd(c); }

        @Override
        public void afterCloseCheck() {
            closersChecked.countDown();
            await(closersChecked, 1_000);
        }
    }

    private static void await(CountDownLatch latch, long millis) {
        try {
            latch.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Closes {@code c} on this thread and on a second one, and waits for both. */
    private static void closeTwice(BufferedConnection c) throws InterruptedException {
        Thread other = new Thread(c::close, "second-closer");
        other.start();
        c.close();
        other.join();
    }

    // -----------------------------------------------------------------------
    // Part 1: the bug. Two closers both pass the plain flag and both free.
    // -----------------------------------------------------------------------

    @Test
    void twoClosersPastAPlainFlag_areDetected() throws InterruptedException {
        var detector = new ConcurrentCloseRaceDetector();
        var freed = new AtomicInteger();
        closeTwice(BufferedConnection.unguarded(new Recording(detector), freed));

        assertEquals(2, freed.get(), "the buffer went back to the pool twice");
        var report = detector.analyze();
        // Overlapping teardowns are concurrentClose; one that finished before the other began is
        // doubleClose. Which one a run sees is up to the scheduler; both mean it was freed twice.
        var v = report.structuredViolations.stream()
                .filter(x -> TORN_DOWN_TWICE.contains(x.attributes().get("issue")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no double-teardown finding:\n" + report));
        assertEquals(IssueSeverity.HIGH, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 2: the fix. The same two closers, the same schedule; one wins.
    // -----------------------------------------------------------------------

    @Test
    void twoClosersBehindACompareAndSet_areClean() throws InterruptedException {
        var detector = new ConcurrentCloseRaceDetector();
        var freed = new AtomicInteger();
        closeTwice(BufferedConnection.guarded(new Recording(detector), freed));

        assertEquals(1, freed.get(), "exactly one closer freed the buffer");
        assertFalse(detector.analyze().hasIssues(), () -> detector.analyze().toString());
    }

    // -----------------------------------------------------------------------
    // Part 3: the other half of the bug. A close that lands inside a read.
    // -----------------------------------------------------------------------

    private static ConcurrentCloseRaceDetector.Report closeDuringRead(boolean guarded) throws InterruptedException {
        var detector = new ConcurrentCloseRaceDetector();
        var probe = new Recording(detector) {
            @Override public void afterCloseCheck() { }
        };
        var freed = new AtomicInteger();
        BufferedConnection c = guarded ? BufferedConnection.guarded(probe, freed)
                : BufferedConnection.unguarded(probe, freed);
        var reading = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        Thread reader = new Thread(() -> c.read(() -> {
            reading.countDown();
            await(closed, 200);          // still reading while the closer runs, if it can
        }), "reader");
        reader.start();
        await(reading, 1_000);
        Thread closer = new Thread(() -> {
            c.close();
            closed.countDown();
        }, "closer");
        closer.start();
        reader.join();
        closer.join();
        return detector.analyze();
    }

    @Test
    void aCloseInsideARead_isDetected() throws InterruptedException {
        var report = closeDuringRead(false);
        assertTrue(report.structuredViolations.stream()
                        .anyMatch(v -> "useDuringClose".equals(v.attributes().get("issue"))),
                () -> "the buffer was freed under the reader:\n" + report);
    }

    @Test
    void aCloseThatWaitsForTheRead_isClean() throws InterruptedException {
        var report = closeDuringRead(true);
        assertFalse(report.hasIssues(), report::toString);
    }

    // -----------------------------------------------------------------------
    // Part 4: under the runner. Every round closes a fresh guarded connection
    // from two threads; the detector is reached through AsyncTestContext and
    // the run passes clean. failOn = HIGH makes a finding fail the test: swap in
    // unguarded(...) and it does.
    // -----------------------------------------------------------------------

    @AsyncTest(threads = 4, invocations = 25, includes = DetectorType.CONCURRENT_CLOSE_RACE,
               failOn = FailOn.HIGH)
    void guardedConnectionUnderTheRunner() throws InterruptedException {
        var probe = new Recording(AsyncTestContext.concurrentCloseRaceDetector());
        closeTwice(BufferedConnection.guarded(probe, new AtomicInteger()));
    }
}
