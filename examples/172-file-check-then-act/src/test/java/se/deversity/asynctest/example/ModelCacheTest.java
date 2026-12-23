package se.deversity.asynctest.example;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.FileCheckThenActDetector;
import se.deversity.asynctest.diagnostics.IssueSeverity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Test for ModelCache.
 *
 * ========================================================================
 * DETECTOR: FileCheckThenActDetector (DetectorType.FILE_CHECK_THEN_ACT)
 * ========================================================================
 *
 * A file that was missing when a thread looked may be there when it writes.
 *
 * THE BUG:
 *   - ModelCache.fetchInPlace: if (!exists) { download; write in place }
 *
 * THE FIX:
 *   - ModelCache.fetch: one lock, a temporary file and an atomic move
 */
class ModelCacheTest {

    private static final byte[] MODEL = {1, 2, 3};

    @TempDir
    private static Path dir;

    /** A download slow enough for a second request to arrive: it waits for one, though not for long. */
    private static ModelCache.Source slowDownload() {
        var requests = new CountDownLatch(2);
        return () -> {
            requests.countDown();
            requests.await(200, TimeUnit.MILLISECONDS);
            return MODEL;
        };
    }

    private static ModelCache.Probe recordingTo(FileCheckThenActDetector detector) {
        return new ModelCache.Probe() {
            @Override
            public void absent(Path file) {
                detector.recordCheckedAbsent(file);
            }

            @Override
            public void writing(Path file) {
                detector.recordWrite(file);
            }
        };
    }

    // -----------------------------------------------------------------------
    // Part 1: one request at a time, both methods work.
    // -----------------------------------------------------------------------

    @Test
    void bothWorkSequentially() throws Exception {
        var cache = new ModelCache(dir, () -> MODEL, ModelCache.Probe.NONE);

        assertArrayEquals(MODEL, Files.readAllBytes(cache.fetchInPlace("a.bin")));
        assertArrayEquals(MODEL, Files.readAllBytes(cache.fetch("b.bin")));
    }

    // -----------------------------------------------------------------------
    // Part 2: the bug. Two requests both download and both write.
    // -----------------------------------------------------------------------

    @Test
    void fetchInPlace_writesTwice() throws Exception {
        var detector = new FileCheckThenActDetector();
        var cache = new ModelCache(dir, slowDownload(), recordingTo(detector));
        Runnable request = () -> {
            try {
                cache.fetchInPlace("c.bin");
            } catch (IOException e) {
                throw new IllegalStateException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        var first = new Thread(request);
        var second = new Thread(request);
        first.start();
        second.start();
        first.join();
        second.join();

        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("staleAbsence", v.attributes().get("issue"));
        assertEquals("c.bin", v.attributes().get("file"));
        assertEquals(IssueSeverity.MEDIUM, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 3: under the runner. failOn = MEDIUM fails the test on a finding,
    // so switching fetch() to fetchInPlace turns it red.
    // -----------------------------------------------------------------------

    private static ModelCache shared;

    @BeforeAll
    static void openTheCache() {
        shared = new ModelCache(dir, slowDownload(), new ModelCache.Probe() {
            @Override
            public void absent(Path file) {
                AsyncTestContext.fileCheckThenActDetector().recordCheckedAbsent(file);
            }

            @Override
            public void writing(Path file) {
                AsyncTestContext.fileCheckThenActDetector().recordWrite(file);
            }
        });
    }

    private static Path fetch(String name) throws IOException, InterruptedException {
        return shared.fetch(name);
    }

    @AsyncTest(threads = 2, invocations = 3, timeoutMs = 30_000,
               includes = {DetectorType.FILE_CHECK_THEN_ACT}, failOn = FailOn.MEDIUM)
    void requestsUnderTheRunner() throws Exception {
        assertArrayEquals(MODEL, Files.readAllBytes(fetch("d.bin")));
    }
}
