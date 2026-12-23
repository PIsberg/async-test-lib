package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 27, resource lifecycle and I/O: {@code BLOCKING_IO_UNDER_LOCK}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records one
 * blocking read made inside a held monitor through the public recording API, and asserts in
 * {@code @AfterAll} that the finding came back out through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/13-lifecycle-and-io.md} entry 153 for the buggy-vs-fixed pair.
 */
class Phase27BlockingIoFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "BlockingIoUnderLockDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 1, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.BLOCKING_IO_UNDER_LOCK})
    void blockingIoUnderLock() {
        reachable("blockingIoUnderLockDetector()", AsyncTestContext::blockingIoUnderLockDetector);

        // The hazard: a blocking read made while the cache's monitor is held.
        Object cache = new Object();
        synchronized (cache) {
            AsyncTestContext.blockingIoUnderLockDetector().recordBlockingIo(cache, new Object(), "read");
        }
    }
}
