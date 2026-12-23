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
 * Phase 27, resource lifecycle: {@code POOLED_OBJECT_USE_AFTER_RETURN}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records one pooled
 * object returned twice through its public recording API, and asserts in {@code @AfterAll} that the
 * finding came back out through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/13-lifecycle-and-io.md} entry 151 for the buggy-vs-fixed pair.
 */
class Phase27PooledObjectFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "PooledObjectUseAfterReturnDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 1, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.POOLED_OBJECT_USE_AFTER_RETURN})
    void pooledObjectUseAfterReturn() {
        reachable("pooledObjectUseAfterReturnDetector()", AsyncTestContext::pooledObjectUseAfterReturnDetector);

        // The hazard: one connection returned on the error path and again in the finally.
        var detector = AsyncTestContext.pooledObjectUseAfterReturnDetector();
        Object pool = new Object();
        Object connection = new Object();
        detector.recordBorrowed(pool, connection);
        detector.recordReturned(pool, connection);
        detector.recordReturned(pool, connection);
    }
}
