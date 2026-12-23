package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 28, executor and synchronizer misuse: {@code DISCARDED_TASK_FUTURE}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records one task a
 * full pool dropped with the public recording API, and asserts in {@code @AfterAll} that the finding
 * came back out through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/14-synchronizers-and-executors.md} entry 165 for the
 * buggy-vs-fixed pair.
 */
class Phase28DiscardedTaskFutureFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "DiscardedTaskFutureDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.DISCARDED_TASK_FUTURE})
    void discardedTaskFuture() throws InterruptedException {
        reachable("discardedTaskFutureDetector()", AsyncTestContext::discardedTaskFutureDetector);

        // The hazard: the one worker is busy, so the second task is dropped and its future never completes.
        var detector = AsyncTestContext.discardedTaskFutureDetector();
        var gate = new CountDownLatch(1);
        var pool = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new SynchronousQueue<>(),
                new ThreadPoolExecutor.DiscardPolicy());
        try {
            pool.submit(() -> {
                gate.await();
                return null;
            });
            Future<String> dropped = pool.submit(() -> "never");
            detector.recordSubmitted(pool, dropped, "loader");
        } finally {
            gate.countDown();
            pool.shutdown();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }
}
