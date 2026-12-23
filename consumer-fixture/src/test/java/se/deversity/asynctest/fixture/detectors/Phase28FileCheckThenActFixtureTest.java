package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.nio.file.Path;
import java.util.concurrent.CyclicBarrier;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 28, executor, synchronizer and JDK service misuse: {@code FILE_CHECK_THEN_ACT}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records two threads
 * that both find no file and both write it through the public recording API, and asserts in
 * {@code @AfterAll} that the finding came back out through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/14-synchronizers-and-executors.md} entry 169 for the
 * buggy-vs-fixed pair.
 */
class Phase28FileCheckThenActFixtureTest {

    private static final CyclicBarrier BOTH_CHECKED = new CyclicBarrier(2);

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "FileCheckThenActDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.FILE_CHECK_THEN_ACT})
    void fileCheckThenAct() throws Exception {
        reachable("fileCheckThenActDetector()", AsyncTestContext::fileCheckThenActDetector);

        // The hazard: neither thread's check holds by the time it writes. No file is touched.
        Path model = Path.of("model.bin");
        AsyncTestContext.fileCheckThenActDetector().recordCheckedAbsent(model);
        BOTH_CHECKED.await();
        AsyncTestContext.fileCheckThenActDetector().recordWrite(model);
    }
}
