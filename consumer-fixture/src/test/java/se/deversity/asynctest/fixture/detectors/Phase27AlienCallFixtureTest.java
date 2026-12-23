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
 * Phase 27, resource lifecycle: {@code ALIEN_CALL_UNDER_LOCK}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, runs one callback
 * that blocks inside its caller's monitor through the public recording API, and asserts in
 * {@code @AfterAll} that the finding came back out through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/13-lifecycle-and-io.md} entry 152 for the buggy-vs-fixed pair.
 */
class Phase27AlienCallFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "AlienCallUnderLockDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 1, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.ALIEN_CALL_UNDER_LOCK})
    void alienCallUnderLock() {
        reachable("alienCallUnderLockDetector()", AsyncTestContext::alienCallUnderLockDetector);

        // The hazard: a listener that blocks while its notifier holds its own monitor.
        var detector = AsyncTestContext.alienCallUnderLockDetector();
        Object notifier = new Object();
        synchronized (notifier) {
            detector.enterCallback(notifier, "listener");
            detector.recordBlocking("Future.get");
            detector.exitCallback();
        }
    }
}
