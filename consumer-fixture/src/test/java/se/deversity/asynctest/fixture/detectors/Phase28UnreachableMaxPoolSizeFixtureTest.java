package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 28, executor and synchronizer misuse: {@code UNREACHABLE_MAX_POOL_SIZE}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records one pool with
 * tasks waiting at its core size through the public recording API, and asserts in {@code @AfterAll}
 * that the finding came back out through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/14-synchronizers-and-executors.md} entry 167 for the
 * buggy-vs-fixed pair.
 */
class Phase28UnreachableMaxPoolSizeFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "UnreachableMaxPoolSizeDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.UNREACHABLE_MAX_POOL_SIZE})
    void unreachableMaxPoolSize() throws InterruptedException {
        reachable("unreachableMaxPoolSizeDetector()", AsyncTestContext::unreachableMaxPoolSizeDetector);

        // The hazard: the second task waits, because an unbounded queue never makes the pool grow.
        var gate = new CountDownLatch(1);
        var running = new CountDownLatch(1);
        var pool = new ThreadPoolExecutor(1, 4, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        try {
            pool.submit(() -> {
                running.countDown();
                gate.await();
                return null;
            });
            running.await();
            pool.submit(() -> "waits");
            AsyncTestContext.unreachableMaxPoolSizeDetector().recordTaskSubmitted(pool, "orders");
        } finally {
            gate.countDown();
            pool.shutdown();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }
}
