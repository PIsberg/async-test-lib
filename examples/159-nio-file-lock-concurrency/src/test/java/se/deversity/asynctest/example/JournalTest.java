package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.NioFileLockConcurrencyDetector;
import se.deversity.asynctest.example.service.Journal;

import java.io.IOException;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Test for Journal.
 *
 * ========================================================================
 * DETECTOR: NioFileLockConcurrencyDetector
 *           (DetectorType.NIO_FILE_LOCK_CONCURRENCY)
 * ========================================================================
 *
 * A FileLock is held by the whole JVM. Two threads that lock the same
 * file, even through two channels, do not wait for each other: the
 * second throws OverlappingFileLockException whenever the holds meet.
 * In a quiet test they rarely meet, so the bug ships.
 *
 * THE BUG:
 *   - a FileLock as the only guard against other threads of this JVM
 *
 * THE FIX:
 *   - one ReentrantLock per file held from lock() to release(); the
 *     FileLock is for other processes
 */
class JournalTest {

    @TempDir
    static Path dir;

    private static Journal.Probe recording(NioFileLockConcurrencyDetector d) {
        return new Journal.Probe() {
            @Override
            public void locking(Path file) {
                d.recordLockAttempt(file, 0, Long.MAX_VALUE);
            }

            @Override
            public void locked(Path file, FileLock lock) {
                d.recordLockAcquired(file, lock);
            }

            @Override
            public AutoCloseable holding(Object jvmLock) {
                return AsyncTestContext.holdingLock(jvmLock)::close;
            }
        };
    }

    /** Two threads append one after the other: the holds never meet. */
    private static int twoAppendersInTurn(Journal journal) throws InterruptedException {
        AtomicInteger overlapped = new AtomicInteger();
        Runnable append = () -> {
            try {
                journal.append(new byte[] {1});
            } catch (OverlappingFileLockException e) {
                overlapped.incrementAndGet();
            }
        };
        for (String name : new String[] {"appender-1", "appender-2"}) {
            Thread t = new Thread(append, name);
            t.start();
            t.join();
        }
        return overlapped.get();
    }

    // -----------------------------------------------------------------------
    // Part 1: the bug, caught even though nothing collided this time.
    // -----------------------------------------------------------------------

    @Test
    void processLockOnly_isUnserializedEvenWithoutACollision() throws Exception {
        var detector = new NioFileLockConcurrencyDetector();
        Path file = Files.createTempFile(dir, "journal", ".bin");
        int overlapped = twoAppendersInTurn(Journal.processLockOnly(file, recording(detector)));

        assertEquals(0, overlapped, "the holds did not meet this time");
        var report = detector.analyze();
        assertEquals(1, report.structuredViolations.size(), report::toString);
        assertEquals("unserializedFileLock", report.structuredViolations.get(0).attributes().get("issue"));
        assertEquals(IssueSeverity.HIGH, report.structuredViolations.get(0).severity());
    }

    // -----------------------------------------------------------------------
    // Part 2: the fix. One JVM lock around each file lock.
    // -----------------------------------------------------------------------

    @Test
    void withJvmLock_isSilent() throws Exception {
        var detector = new NioFileLockConcurrencyDetector();
        Path file = Files.createTempFile(dir, "journal", ".bin");
        twoAppendersInTurn(Journal.withJvmLock(file, recording(detector)));

        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    // -----------------------------------------------------------------------
    // Part 3: a lock left valid is reported at the end of the round.
    // -----------------------------------------------------------------------

    @Test
    void leakedLock_isMedium() throws IOException {
        var detector = new NioFileLockConcurrencyDetector();
        Path file = Files.createTempFile(dir, "journal", ".bin");
        try (var ch = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.WRITE)) {
            detector.recordLockAcquired(file, ch.lock());        // never released
            var report = detector.analyze();
            assertEquals("leakedFileLock", report.structuredViolations.get(0).attributes().get("issue"));
            assertEquals(IssueSeverity.MEDIUM, report.structuredViolations.get(0).severity());
        }
    }

    // -----------------------------------------------------------------------
    // Part 4: under the runner. Every worker appends to one shared journal
    // that holds a JVM lock; failOn = HIGH fails the test on a finding, so
    // switching SHARED to Journal.processLockOnly turns it red.
    // -----------------------------------------------------------------------

    private static Journal shared;

    private static synchronized Journal shared() throws IOException {
        if (shared == null) {
            shared = Journal.withJvmLock(Files.createTempFile(dir, "shared", ".bin"), new Journal.Probe() {
                @Override
                public void locking(Path file) {
                    AsyncTestContext.nioFileLockConcurrencyDetector().recordLockAttempt(file, 0, Long.MAX_VALUE);
                }

                @Override
                public void locked(Path file, FileLock lock) {
                    AsyncTestContext.nioFileLockConcurrencyDetector().recordLockAcquired(file, lock);
                }

                @Override
                public AutoCloseable holding(Object jvmLock) {
                    return AsyncTestContext.holdingLock(jvmLock)::close;
                }
            });
        }
        return shared;
    }

    @AsyncTest(threads = 4, invocations = 25, timeoutMs = 30_000,
               includes = DetectorType.NIO_FILE_LOCK_CONCURRENCY, failOn = FailOn.HIGH)
    void appendsUnderTheRunner() throws IOException {
        try {
            shared().append(new byte[] {1});
        } catch (OverlappingFileLockException collided) {
            // only the unserialized journal gets here; the detector reports it either way
        }
    }
}
