package se.deversity.asynctest.example;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.BlockingIoUnderLockDetector;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.example.service.SettingsCache;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CyclicBarrier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Test for SettingsCache.
 *
 * ========================================================================
 * DETECTOR: BlockingIoUnderLockDetector (DetectorType.BLOCKING_IO_UNDER_LOCK)
 * ========================================================================
 *
 * A cache that reads a missing key's file inside its own monitor makes
 * every lookup, hits included, wait for whichever thread is on the disk.
 * With a network call instead of a file, that wait is a socket timeout.
 * Nothing fails; the service runs one caller at a time.
 *
 * THE BUG:
 *   - Files.readString inside synchronized (this)
 *
 * THE FIX:
 *   - check under the monitor, read with no lock held, publish with
 *     putIfAbsent
 */
class SettingsCacheTest {

    @TempDir
    static Path dir;

    @BeforeAll
    static void writeSettings() throws IOException {
        for (String key : new String[] {"timeout", "retries", "region", "mode"}) {
            Files.writeString(dir.resolve(key), key + "-value");
        }
    }

    /** Declares the monitor held and records each read, for a detector outside a run. */
    private static SettingsCache.Probe recording(BlockingIoUnderLockDetector d) {
        return new SettingsCache.Probe() {
            @Override
            public void reading(Path file) {
                d.recordBlockingIo(file, "Files.readString");
            }

            @Override
            public AutoCloseable holding(Object cache) {
                return AsyncTestContext.holdingLock(cache)::close;
            }
        };
    }

    /** Two threads meet on a barrier, then each looks up a different missing key. */
    private static void twoLookups(SettingsCache cache) throws Exception {
        var barrier = new CyclicBarrier(2);
        Thread a = new Thread(() -> { await(barrier); cache.get("timeout"); });
        Thread b = new Thread(() -> { await(barrier); cache.get("retries"); });
        a.start();
        b.start();
        a.join();
        b.join();
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // -----------------------------------------------------------------------
    // Part 1: the bug. Two threads each read a file inside the monitor.
    // -----------------------------------------------------------------------

    @Test
    void readUnderTheLock_isAConvoy() throws Exception {
        var detector = new BlockingIoUnderLockDetector();
        twoLookups(SettingsCache.readingUnderTheLock(dir, recording(detector)));

        var report = detector.analyze();
        assertEquals(1, report.structuredViolations.size(), report::toString);
        var v = report.structuredViolations.get(0);
        assertEquals("ioUnderSharedLock", v.attributes().get("issue"));
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertEquals(2, v.attributes().get("threads"));
    }

    // -----------------------------------------------------------------------
    // Part 2: the fix. The same reads, with no lock held.
    // -----------------------------------------------------------------------

    @Test
    void readOutsideTheLock_isSilent() throws Exception {
        var detector = new BlockingIoUnderLockDetector();
        twoLookups(SettingsCache.readingOutsideTheLock(dir, recording(detector)));

        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    // -----------------------------------------------------------------------
    // Part 3: one thread is a weaker claim. It reads under the lock, but no
    // other thread was seen waiting, so the finding is MEDIUM.
    // -----------------------------------------------------------------------

    @Test
    void oneThreadUnderTheLock_isMedium() {
        var detector = new BlockingIoUnderLockDetector();
        SettingsCache.readingUnderTheLock(dir, recording(detector)).get("region");

        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("ioUnderLock", v.attributes().get("issue"));
        assertEquals(IssueSeverity.MEDIUM, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 4: under the runner. Every worker misses on a shared cache that
    // reads outside its monitor; failOn = HIGH fails the test on a finding,
    // so switching SHARED to readingUnderTheLock turns it red.
    // -----------------------------------------------------------------------

    private static SettingsCache shared;

    private static synchronized SettingsCache shared() {
        if (shared == null) {
            shared = SettingsCache.readingOutsideTheLock(dir, new SettingsCache.Probe() {
                @Override
                public void reading(Path file) {
                    AsyncTestContext.blockingIoUnderLockDetector().recordBlockingIo(file, "Files.readString");
                }

                @Override
                public AutoCloseable holding(Object cache) {
                    return AsyncTestContext.holdingLock(cache)::close;
                }
            });
        }
        return shared;
    }

    @AfterAll
    static void forget() {
        shared = null;
    }

    @AsyncTest(threads = 4, invocations = 25, includes = DetectorType.BLOCKING_IO_UNDER_LOCK,
               failOn = FailOn.HIGH)
    void lookupsUnderTheRunner() {
        SettingsCache cache = shared();
        cache.clear();
        cache.get("mode");
    }
}
