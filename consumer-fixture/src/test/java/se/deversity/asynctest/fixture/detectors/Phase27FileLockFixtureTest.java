package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.nio.file.Path;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 27, resource lifecycle and I/O: {@code NIO_FILE_LOCK_CONCURRENCY}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records two
 * threads attempting overlapping locks on one file through the public recording API, and asserts
 * in {@code @AfterAll} that the finding came back out through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/13-lifecycle-and-io.md} entry 156 for the buggy-vs-fixed pair.
 */
class Phase27FileLockFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "NioFileLockConcurrencyDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 1, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.NIO_FILE_LOCK_CONCURRENCY})
    void nioFileLockConcurrency() throws InterruptedException {
        reachable("nioFileLockConcurrencyDetector()", AsyncTestContext::nioFileLockConcurrencyDetector);

        // The hazard: two threads of one JVM lock the same file with nothing between them.
        var detector = AsyncTestContext.nioFileLockConcurrencyDetector();
        Path journal = Path.of("fixture-journal.bin");
        detector.recordLockAttempt(journal, 0, Long.MAX_VALUE);
        Thread other = new Thread(() -> detector.recordLockAttempt(journal, 0, Long.MAX_VALUE));
        other.start();
        other.join();
    }
}
