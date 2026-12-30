package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.util.concurrent.ConcurrentHashMap;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 28, executor, synchronizer and JDK service misuse: {@code CONCURRENT_MAP_BLOCKING_COMPUTE}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records a remote call
 * inside a map's function through the public recording API, and asserts in {@code @AfterAll} that the
 * finding came back out through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/14-synchronizers-and-executors.md} entry 170 for the
 * buggy-vs-fixed pair.
 */
class Phase28ConcurrentMapBlockingComputeFixtureTest {

    private static final ConcurrentHashMap<String, Integer> RATES = new ConcurrentHashMap<>();

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "ConcurrentMapBlockingComputeDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE})
    void concurrentMapBlockingCompute() {
        reachable("concurrentMapBlockingComputeDetector()", AsyncTestContext::concurrentMapBlockingComputeDetector);

        // The hazard: the map keeps the key's bin locked while the function waits for a remote answer.
        var detector = AsyncTestContext.concurrentMapBlockingComputeDetector();
        detector.recordCompute(RATES);
        RATES.computeIfAbsent("EUR", currency -> {
            detector.recordBlockingCall(RATES, "HttpClient.send");
            return 1;
        });
    }
}
