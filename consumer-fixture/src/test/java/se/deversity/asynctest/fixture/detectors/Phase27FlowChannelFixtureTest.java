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
 * Phase 27, resource lifecycle and I/O: {@code KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records two
 * emitters inside emit on one collector through the public recording API, and asserts in
 * {@code @AfterAll} that the finding came back out through {@link AsyncFindings}. Collectors are
 * judged by identity, so a plain object stands in for a kotlinx {@code FlowCollector}.
 *
 * <p>See {@code docs/detector-catalog/13-lifecycle-and-io.md} entry 162 for the buggy-vs-fixed pair.
 */
class Phase27FlowChannelFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "KotlinFlowAndChannelConcurrencyDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 1, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY})
    void kotlinFlowAndChannelConcurrency() {
        reachable("kotlinFlowAndChannelConcurrencyDetector()", AsyncTestContext::kotlinFlowAndChannelConcurrencyDetector);

        // The hazard: two coroutines inside emit on one collector at once.
        var detector = AsyncTestContext.kotlinFlowAndChannelConcurrencyDetector();
        Object collector = new Object();
        detector.recordEmitStart(collector, "first coroutine");
        detector.recordEmitStart(collector, "second coroutine");
        detector.recordEmitEnd(collector, "second coroutine");
        detector.recordEmitEnd(collector, "first coroutine");
    }
}
