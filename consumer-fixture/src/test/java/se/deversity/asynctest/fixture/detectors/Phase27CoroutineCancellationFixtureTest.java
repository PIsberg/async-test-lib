package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 27, resource lifecycle and I/O: {@code COROUTINE_CANCELLATION_SWALLOWING}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records a
 * cancelled job that caught its own cancellation and went on through the public recording API,
 * and asserts in {@code @AfterAll} that the finding came back out through {@link AsyncFindings}.
 * The detector reads any public {@code isCancelled()}, so a cancelled {@code CompletableFuture}
 * stands in for the kotlinx {@code Job} and the fixture needs no Kotlin.
 *
 * <p>See {@code docs/detector-catalog/13-lifecycle-and-io.md} entry 160 for the buggy-vs-fixed pair.
 */
class Phase27CoroutineCancellationFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "CoroutineCancellationSwallowingDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 1, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.COROUTINE_CANCELLATION_SWALLOWING})
    void coroutineCancellationSwallowing() {
        reachable("coroutineCancellationSwallowingDetector()", AsyncTestContext::coroutineCancellationSwallowingDetector);

        // The hazard: a cancelled job catches its own cancellation and goes on.
        var detector = AsyncTestContext.coroutineCancellationSwallowingDetector();
        CompletableFuture<Void> job = new CompletableFuture<>();
        job.cancel(false);
        detector.recordCaught(job, new CancellationException("Job was cancelled"));
        detector.recordContinued(job, "poll loop");
    }
}
