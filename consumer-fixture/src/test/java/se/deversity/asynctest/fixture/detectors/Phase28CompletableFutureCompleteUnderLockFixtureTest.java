package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.util.concurrent.CompletableFuture;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 28, executor, synchronizer and JDK service misuse: {@code COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records a dependent that
 * blocks inside a completion made under a lock through the public recording API, and asserts in
 * {@code @AfterAll} that the finding came back out through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/14-synchronizers-and-executors.md} entry 171 for the
 * buggy-vs-fixed pair.
 */
class Phase28CompletableFutureCompleteUnderLockFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "CompletableFutureCompleteUnderLockDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK})
    void completableFutureCompleteUnderLock() {
        reachable("completableFutureCompleteUnderLockDetector()", AsyncTestContext::completableFutureCompleteUnderLockDetector);

        // The hazard: complete runs the dependent before it returns, with the lock still held.
        var detector = AsyncTestContext.completableFutureCompleteUnderLockDetector();
        var confirmation = new CompletableFuture<String>();
        confirmation.thenAccept(order -> {
            detector.enterDependent("mail");
            detector.recordBlocking("HttpClient.send");
            detector.exitDependent();
        });
        synchronized (this) {
            detector.enterComplete(this);
            confirmation.complete("ok");
            detector.exitComplete();
        }
    }
}
