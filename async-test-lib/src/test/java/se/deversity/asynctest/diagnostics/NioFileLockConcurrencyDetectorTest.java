package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NioFileLockConcurrencyDetectorTest {

    private Path file;

    @BeforeEach
    void createFile() throws IOException {
        file = Files.createTempFile("file-lock", ".bin");
    }

    @AfterEach
    void deleteFile() throws IOException {
        Files.deleteIfExists(file);
    }

    private static List<Object> issues(NioFileLockConcurrencyDetector d) {
        return d.analyze().structuredViolations.stream().map(v -> v.attributes().get("issue")).toList();
    }

    /** Opens its own channel, locks [position, position + size), records, releases. */
    private void lockAndRelease(NioFileLockConcurrencyDetector d, long position, long size) {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            d.recordLockAttempt(file, position, size);
            FileLock lock = ch.lock(position, size, false);
            d.recordLockAcquired(file, lock);
            lock.release();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void onThread(String name, Runnable r) throws InterruptedException {
        Thread t = new Thread(r, name);
        t.start();
        t.join();
    }

    @Test
    void cleanWhenNothingRecorded() {
        var d = new NioFileLockConcurrencyDetector();
        assertFalse(d.analyze().hasIssues());
        assertTrue(d.analyze().toString().contains("clean"));
    }

    @Test
    void twoThreadsLockingOverlappingRangesFireEvenWhenTheHoldsDoNotCollide() throws InterruptedException {
        var d = new NioFileLockConcurrencyDetector();
        onThread("writer-1", () -> lockAndRelease(d, 0, 100));
        onThread("writer-2", () -> lockAndRelease(d, 50, 100));
        var report = d.analyze();
        assertEquals(List.of("unserializedFileLock"), issues(d), report::toString);
        assertEquals(IssueSeverity.HIGH, report.structuredViolations.get(0).severity());
        Map<String, Object> a = report.structuredViolations.get(0).attributes();
        assertTrue(String.valueOf(a.get("file")).endsWith(file.getFileName().toString()));
        assertTrue(String.valueOf(a.get("last")).contains("writer-1"));
        assertTrue(String.valueOf(a.get("last")).contains("writer-2"));
    }

    @Test
    void disjointRangesAreSilent() throws InterruptedException {
        var d = new NioFileLockConcurrencyDetector();
        onThread("writer-1", () -> lockAndRelease(d, 0, 4096));
        onThread("writer-2", () -> lockAndRelease(d, 4096, 4096));
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void oneThreadLockingTwiceIsSilent() {
        var d = new NioFileLockConcurrencyDetector();
        lockAndRelease(d, 0, Long.MAX_VALUE);
        lockAndRelease(d, 0, Long.MAX_VALUE);
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void aCommonJvmLockSerializesTheSpans() throws InterruptedException {
        var d = new NioFileLockConcurrencyDetector();
        var jvmLock = new ReentrantLock();
        Runnable guarded = () -> {
            jvmLock.lock();
            try (var held = HeldLocks.holding(jvmLock)) {
                lockAndRelease(d, 0, Long.MAX_VALUE);
            } finally {
                jvmLock.unlock();
            }
        };
        onThread("writer-1", guarded);
        onThread("writer-2", guarded);
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void aDeclaredButUnheldJvmLockDoesNotSerialize() throws InterruptedException {
        var d = new NioFileLockConcurrencyDetector();
        var jvmLock = new ReentrantLock();
        Runnable claimed = () -> {
            try (var held = HeldLocks.holding(jvmLock)) {     // declared, never locked
                lockAndRelease(d, 0, Long.MAX_VALUE);
            }
        };
        onThread("writer-1", claimed);
        onThread("writer-2", claimed);
        assertEquals(List.of("unserializedFileLock"), issues(d));
    }

    @Test
    void differentFilesAreSilent() throws Exception {
        var d = new NioFileLockConcurrencyDetector();
        Path other = Files.createTempFile("file-lock-other", ".bin");
        try {
            onThread("writer-1", () -> lockAndRelease(d, 0, 10));
            onThread("writer-2", () -> {
                d.recordLockAttempt(other, 0, 10);
            });
        } finally {
            Files.deleteIfExists(other);
        }
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void anAcquiredLockWithNoAttemptCountsAsTheAttempt() throws InterruptedException {
        var d = new NioFileLockConcurrencyDetector();
        Runnable acquireOnly = () -> {
            try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
                FileLock lock = ch.lock();
                d.recordLockAcquired(file, lock);
                lock.release();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
        onThread("writer-1", acquireOnly);
        onThread("writer-2", acquireOnly);
        assertEquals(List.of("unserializedFileLock"), issues(d));
    }

    @Test
    void aLockStillValidAtRoundEndIsLeaked() throws IOException {
        var d = new NioFileLockConcurrencyDetector();
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            d.recordLockAcquired(file, ch.lock());          // never released
            d.markInvocationStart();
            var report = d.analyze();
            assertEquals(List.of("leakedFileLock"), issues(d), report::toString);
            assertEquals(IssueSeverity.MEDIUM, report.structuredViolations.get(0).severity());
        }
    }

    @Test
    void roundsAreJudgedSeparately() throws InterruptedException {
        var d = new NioFileLockConcurrencyDetector();
        onThread("writer-1", () -> lockAndRelease(d, 0, 10));
        d.markInvocationStart();
        onThread("writer-2", () -> lockAndRelease(d, 0, 10));
        assertFalse(d.analyze().hasIssues(), "the two locks were in different rounds");
    }

    @Test
    void countsAccumulateAcrossRoundsAndAnalyzeIsIdempotent() throws InterruptedException {
        var d = new NioFileLockConcurrencyDetector();
        for (int round = 0; round < 3; round++) {
            d.markInvocationStart();
            onThread("writer-1", () -> lockAndRelease(d, 0, 10));
            onThread("writer-2", () -> lockAndRelease(d, 0, 10));
        }
        var a = d.analyze();
        assertEquals(1, a.structuredViolations.size());
        assertEquals(3, a.structuredViolations.get(0).attributes().get("count"));
        assertEquals(a.violations, d.analyze().violations);
    }

    @Test
    void nullsAndReset() throws InterruptedException {
        var d = new NioFileLockConcurrencyDetector();
        d.recordLockAttempt(null, 0, 1);
        d.recordLockAcquired(null, null);
        d.recordLockAcquired(file, null);
        d.recordLockAttempt(file, -1, 1);
        d.recordLockAttempt(file, 0, -1);
        assertFalse(d.analyze().hasIssues());
        onThread("writer-1", () -> lockAndRelease(d, 0, 10));
        onThread("writer-2", () -> lockAndRelease(d, 0, 10));
        assertTrue(d.analyze().hasIssues());
        d.reset();
        assertFalse(d.analyze().hasIssues());
    }
}
