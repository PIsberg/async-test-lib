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
 * Phase 28, executor, synchronizer and JDK service misuse: {@code SHUTDOWN_HOOK_MISUSE}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records a shutdown
 * hook that each thread leaves registered,
 * through the public recording API, and asserts in {@code @AfterAll} that the finding came back out
 * through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/14-synchronizers-and-executors.md} entry 179 for the
 * buggy-vs-fixed pair.
 */
class Phase28ShutdownHookMisuseFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "ShutdownHookMisuseDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.SHUTDOWN_HOOK_MISUSE})
    void shutdownHookMisuse() {
        reachable("shutdownHookMisuseDetector()", AsyncTestContext::shutdownHookMisuseDetector);

        // The hazard: the JVM keeps a hook, and all it refers to, until it ends. Recorded only, so it keeps none here.
        AsyncTestContext.shutdownHookMisuseDetector().recordRegistered(new Thread(() -> { }));
    }
}
