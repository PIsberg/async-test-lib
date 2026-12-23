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
 * Phase 27, resource lifecycle and I/O: {@code VIRTUAL_THREAD_NATIVE_CARRIER_HOLD}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records a 12 ms
 * native call on a virtual thread through the public recording API, and asserts in
 * {@code @AfterAll} that the finding came back out through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/13-lifecycle-and-io.md} entry 163 for the buggy-vs-fixed pair.
 */
class Phase27NativeCarrierHoldFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "VirtualThreadNativeCarrierHoldDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 1, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.VIRTUAL_THREAD_NATIVE_CARRIER_HOLD})
    void virtualThreadNativeCarrierHold() throws InterruptedException {
        reachable("virtualThreadNativeCarrierHoldDetector()", AsyncTestContext::virtualThreadNativeCarrierHoldDetector);

        // The hazard: a virtual thread held inside a native call past the 10 ms threshold.
        var detector = AsyncTestContext.virtualThreadNativeCarrierHoldDetector();
        Thread.ofVirtual().start(() -> {
            detector.recordNativeEnter("fsync");
            try {
                Thread.sleep(12);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                detector.recordNativeExit("fsync");
            }
        }).join();
    }
}
