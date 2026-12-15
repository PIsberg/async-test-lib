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
 * Phase 27, resource lifecycle and I/O: {@code UNSTRUCTURED_COROUTINE_LEAK}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records a job that
 * is still active when the run ends through the public recording API, and asserts in
 * {@code @AfterAll} that the finding came back out through {@link AsyncFindings}. The detector
 * reads any public {@code isActive()}, so {@link ActiveJob} stands in for the kotlinx {@code Job}.
 *
 * <p>See {@code docs/detector-catalog/13-lifecycle-and-io.md} entry 161 for the buggy-vs-fixed pair.
 */
class Phase27CoroutineLeakFixtureTest {

    /** A job that never completes. */
    public static final class ActiveJob {
        public boolean isActive() {
            return true;
        }
    }

    private static final ActiveJob LEAKED = new ActiveJob();
    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "UnstructuredCoroutineLeakDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 1, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.UNSTRUCTURED_COROUTINE_LEAK})
    void unstructuredCoroutineLeak() {
        reachable("unstructuredCoroutineLeakDetector()", AsyncTestContext::unstructuredCoroutineLeakDetector);

        // The hazard: a launched job nothing awaits or cancels, still active when the run ends.
        AsyncTestContext.unstructuredCoroutineLeakDetector().recordLaunched(LEAKED, "GlobalScope.launch");
    }
}
