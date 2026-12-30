package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.util.concurrent.locks.LockSupport;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 28, executor, synchronizer and JDK service misuse: {@code LOCK_SUPPORT_MISUSE}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records a park
 * inside the monitor it names,
 * through the public recording API, and asserts in {@code @AfterAll} that the finding came back out
 * through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/14-synchronizers-and-executors.md} entry 176 for the
 * buggy-vs-fixed pair.
 */
class Phase28LockSupportMisuseFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "LockSupportMisuseDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.LOCK_SUPPORT_MISUSE})
    void lockSupportMisuse() {
        reachable("lockSupportMisuseDetector()", AsyncTestContext::lockSupportMisuseDetector);

        // The hazard: park releases no lock, so whoever is to unpark this thread cannot take it.
        var detector = AsyncTestContext.lockSupportMisuseDetector();
        Object monitor = new Object();
        synchronized (monitor) {
            detector.recordPark(monitor);
            LockSupport.parkNanos(1_000);
            detector.recordParkReturned();
        }
    }
}
