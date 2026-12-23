package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.lang.ref.Cleaner;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 28, executor and synchronizer misuse: {@code BLOCKING_CLEANER_ACTION}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records a blocking
 * call from a Cleaner's own thread through the public recording API, and asserts in
 * {@code @AfterAll} that the finding came back out through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/14-synchronizers-and-executors.md} entry 168 for the
 * buggy-vs-fixed pair.
 */
class Phase28BlockingCleanerActionFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "BlockingCleanerActionDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.BLOCKING_CLEANER_ACTION})
    void blockingCleanerAction() throws InterruptedException {
        reachable("blockingCleanerActionDetector()", AsyncTestContext::blockingCleanerActionDetector);

        // The hazard: the action waits on the thread that runs every other action. The detector is
        // fetched here because the Cleaner's thread belongs to no test.
        var detector = AsyncTestContext.blockingCleanerActionDetector();
        var ran = new CountDownLatch(1);
        Cleaner.create().register(new Object(), () -> {
            detector.recordBlockingCall("CountDownLatch.await");
            ran.countDown();
        });
        for (int i = 0; i < 500 && ran.getCount() > 0; i++) {
            System.gc();
            ran.await(20, TimeUnit.MILLISECONDS);
        }
    }
}
