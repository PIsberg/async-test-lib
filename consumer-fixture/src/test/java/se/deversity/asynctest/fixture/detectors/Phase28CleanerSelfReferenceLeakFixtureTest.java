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
 * Phase 28, executor, synchronizer and JDK service misuse: {@code CLEANER_SELF_REFERENCE_LEAK}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records a registration
 * whose cleaning action holds the object it was registered for,
 * through the public recording API, and asserts in {@code @AfterAll} that the finding came back out
 * through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/14-synchronizers-and-executors.md} entry 174 for the
 * buggy-vs-fixed pair.
 */
class Phase28CleanerSelfReferenceLeakFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "CleanerSelfReferenceLeakDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.CLEANER_SELF_REFERENCE_LEAK})
    void cleanerSelfReferenceLeak() {
        reachable("cleanerSelfReferenceLeakDetector()", AsyncTestContext::cleanerSelfReferenceLeakDetector);

        // The hazard: the Cleaner keeps the action, and the action keeps the object it waits for.
        StringBuilder handle = new StringBuilder("open");
        AsyncTestContext.cleanerSelfReferenceLeakDetector().recordRegistration(handle, () -> handle.setLength(0));
    }
}
