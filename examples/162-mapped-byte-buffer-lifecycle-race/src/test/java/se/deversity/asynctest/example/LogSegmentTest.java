package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.MappedByteBufferLifecycleRaceDetector;
import se.deversity.asynctest.example.service.LogSegment;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test for LogSegment.
 *
 * ========================================================================
 * DETECTOR: MappedByteBufferLifecycleRaceDetector
 *           (DetectorType.MAPPED_BYTE_BUFFER_LIFECYCLE_RACE)
 * ========================================================================
 *
 * A MappedByteBuffer has no close(); storage engines unmap with
 * Unsafe.invokeCleaner. A slice read after the unmap crashes the JVM with
 * SIGSEGV or reads another mapping's bytes. A closed flag checked before
 * the read does not stop it: the unmap can land between check and read.
 *
 * THE BUG:
 *   - if (!closed) slice.get(..) while a closer unmaps
 *
 * THE FIX:
 *   - read under a read lock, unmap under the write lock
 */
class LogSegmentTest {

    @TempDir
    static Path dir;

    private static LogSegment.Probe recording(MappedByteBufferLifecycleRaceDetector d) {
        return new LogSegment.Probe() {
            @Override
            public void mapped(Path file, ByteBuffer mapping) {
                d.recordMapped(file, mapping, 0);
            }

            @Override
            public void viewed(ByteBuffer parent, ByteBuffer view, long offset) {
                d.recordView(parent, view, offset);
            }

            @Override
            public void reading(ByteBuffer buffer) {
                d.recordAccess(buffer);
            }

            @Override
            public void unmapping(ByteBuffer mapping) {
                d.recordUnmap(mapping);
            }
        };
    }

    /** A reader holds between its check and its read while a closer closes the segment. */
    private static boolean closeDuringARead(LogSegment segment) throws InterruptedException {
        CountDownLatch checked = new CountDownLatch(1);
        CountDownLatch closedLatch = new CountDownLatch(1);
        boolean[] closerFirst = new boolean[1];
        Thread reader = new Thread(() -> segment.read(0, () -> {
            checked.countDown();
            try {
                closerFirst[0] = closedLatch.await(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }), "reader");
        Thread closer = new Thread(() -> {
            try {
                checked.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            segment.close();
            closedLatch.countDown();
        }, "closer");
        reader.start();
        closer.start();
        reader.join();
        closer.join();
        return closerFirst[0];
    }

    // -----------------------------------------------------------------------
    // Part 1: the bug. The closer unmaps between the reader's check and read.
    // -----------------------------------------------------------------------

    @Test
    void flagGuarded_readAfterUnmapIsCritical() throws Exception {
        var detector = new MappedByteBufferLifecycleRaceDetector();
        boolean closerFirst = closeDuringARead(
                LogSegment.flagGuarded(Files.createTempFile(dir, "seg", ".log"), recording(detector)));

        assertTrue(closerFirst, "the unmap landed between the check and the read");
        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("useAfterUnmap", v.attributes().get("issue"));
        assertEquals(IssueSeverity.CRITICAL, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 2: the fix. The unmap waits for the read.
    // -----------------------------------------------------------------------

    @Test
    void lockGuarded_unmapWaitsForTheRead() throws Exception {
        var detector = new MappedByteBufferLifecycleRaceDetector();
        boolean closerFirst = closeDuringARead(
                LogSegment.lockGuarded(Files.createTempFile(dir, "seg", ".log"), recording(detector)));

        assertFalse(closerFirst, "the write lock held the closer");
        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    // -----------------------------------------------------------------------
    // Part 3: truncating the file below a live mapping.
    // -----------------------------------------------------------------------

    @Test
    void truncateUnderALiveMapping_isHigh() throws IOException {
        var detector = new MappedByteBufferLifecycleRaceDetector();
        Path file = Files.createTempFile(dir, "seg", ".log");
        LogSegment segment = LogSegment.lockGuarded(file, recording(detector));
        detector.recordTruncate(file, 0);            // channel.truncate(0), with the segment still mapped
        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("truncatedUnderMapping", v.attributes().get("issue"));
        assertEquals(IssueSeverity.HIGH, v.severity());
        segment.read(0, LogSegment.Gap.NONE);        // keeps the mapping reachable until here
    }

    // -----------------------------------------------------------------------
    // Part 4: under the runner. Every worker opens its own lock-guarded
    // segment and races a closer against its read; failOn = HIGH fails the
    // test on a finding, so switching segmentFor() to flagGuarded turns it red.
    // -----------------------------------------------------------------------

    private static LogSegment segmentFor(Path file) {
        var d = AsyncTestContext.mappedByteBufferLifecycleRaceDetector();
        return LogSegment.lockGuarded(file, recording(d));
    }

    @AsyncTest(threads = 4, invocations = 10, timeoutMs = 60_000,
               includes = DetectorType.MAPPED_BYTE_BUFFER_LIFECYCLE_RACE, failOn = FailOn.HIGH)
    void readsAndClosesUnderTheRunner() throws Exception {
        closeDuringARead(segmentFor(Files.createTempFile(dir, "seg", ".log")));
    }
}
