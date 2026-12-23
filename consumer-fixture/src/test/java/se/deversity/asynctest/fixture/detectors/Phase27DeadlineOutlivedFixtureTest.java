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
 * Phase 27, resource lifecycle and I/O: {@code DEADLINE_OUTLIVED_MUTATION}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records one write
 * made by an attempt whose deadline had expired through the public recording API, and asserts in
 * {@code @AfterAll} that the finding came back out through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/13-lifecycle-and-io.md} entry 154 for the buggy-vs-fixed pair.
 */
class Phase27DeadlineOutlivedFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "DeadlineOutlivedMutationDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 1, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.DEADLINE_OUTLIVED_MUTATION})
    void deadlineOutlivedMutation() {
        reachable("deadlineOutlivedMutationDetector()", AsyncTestContext::deadlineOutlivedMutationDetector);

        // The hazard: an attempt writes shared state after its caller gave up on it.
        var detector = AsyncTestContext.deadlineOutlivedMutationDetector();
        Object attempt = new Object();
        detector.recordDeadlineExpired(attempt);
        detector.recordMutation(attempt, "ledger");
    }
}
