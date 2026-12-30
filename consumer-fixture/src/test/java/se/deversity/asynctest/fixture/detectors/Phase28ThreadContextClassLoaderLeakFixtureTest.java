package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.net.URL;
import java.net.URLClassLoader;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 28, executor, synchronizer and JDK service misuse: {@code THREAD_CONTEXT_CLASSLOADER_LEAK}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records a task
 * that ends with another context class loader on its thread than it began with,
 * through the public recording API, and asserts in {@code @AfterAll} that the finding came back out
 * through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/14-synchronizers-and-executors.md} entry 173 for the
 * buggy-vs-fixed pair.
 */
class Phase28ThreadContextClassLoaderLeakFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "ThreadContextClassLoaderLeakDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.THREAD_CONTEXT_CLASSLOADER_LEAK})
    void threadContextClassLoaderLeak() {
        reachable("threadContextClassLoaderLeakDetector()", AsyncTestContext::threadContextClassLoaderLeakDetector);

        // The hazard: the setting stays on the thread, and the next task runs with it.
        var detector = AsyncTestContext.threadContextClassLoaderLeakDetector();
        Thread worker = Thread.currentThread();
        ClassLoader before = worker.getContextClassLoader();
        detector.recordTaskStart();
        worker.setContextClassLoader(new URLClassLoader("plugin", new URL[0], before));
        detector.recordTaskEnd();
        worker.setContextClassLoader(before);
    }
}
