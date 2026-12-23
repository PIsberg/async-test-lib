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
 * Phase 27, resource lifecycle: {@code CONCURRENT_CLOSE_RACE}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records two
 * teardowns of one resource from two threads through its public recording API, and asserts in
 * {@code @AfterAll} that the finding came back out through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/13-lifecycle-and-io.md} entry 150 for the buggy-vs-fixed pair.
 */
class Phase27ConcurrentCloseFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "ConcurrentCloseRaceDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 1, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.CONCURRENT_CLOSE_RACE})
    void concurrentCloseRace() throws InterruptedException {
        reachable("concurrentCloseRaceDetector()", AsyncTestContext::concurrentCloseRaceDetector);

        // The hazard: a second thread starts the teardown while this one is still inside it.
        var detector = AsyncTestContext.concurrentCloseRaceDetector();
        Object resource = new Object();
        detector.recordCloseStart(resource);
        Thread second = new Thread(() -> detector.recordCloseStart(resource), "second-closer");
        second.start();
        second.join();
        detector.recordCloseEnd(resource);
    }
}
