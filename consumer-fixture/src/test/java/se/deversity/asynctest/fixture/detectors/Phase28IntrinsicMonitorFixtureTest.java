package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.util.concurrent.locks.ReentrantLock;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 28, executor and synchronizer misuse: {@code INTRINSIC_MONITOR_ON_SYNCHRONIZER}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records one lock used
 * through its monitor and through its API with the public recording API, and asserts in
 * {@code @AfterAll} that the finding came back out through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/14-synchronizers-and-executors.md} entry 164 for the
 * buggy-vs-fixed pair.
 */
class Phase28IntrinsicMonitorFixtureTest {

    private static final ReentrantLock LOCK = new ReentrantLock();

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "IntrinsicMonitorOnSynchronizerDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.INTRINSIC_MONITOR_ON_SYNCHRONIZER})
    void intrinsicMonitorOnSynchronizer() {
        reachable("intrinsicMonitorOnSynchronizerDetector()", AsyncTestContext::intrinsicMonitorOnSynchronizerDetector);

        // The hazard: the lock's monitor and the lock itself exclude nobody from each other.
        var detector = AsyncTestContext.intrinsicMonitorOnSynchronizerDetector();
        synchronized (LOCK) {
            detector.recordMonitorEnter(LOCK, "stock");
        }
        LOCK.lock();
        try {
            detector.recordApiUse(LOCK, "stock");
        } finally {
            LOCK.unlock();
        }
    }
}
