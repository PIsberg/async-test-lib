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
 * Phase 28, executor, synchronizer and JDK service misuse: {@code NON_PARALLEL_CAPABLE_CLASSLOADER}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records loads
 * with a class loader that is not registered as parallel capable,
 * through the public recording API, and asserts in {@code @AfterAll} that the finding came back out
 * through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/14-synchronizers-and-executors.md} entry 178 for the
 * buggy-vs-fixed pair.
 */
class Phase28NonParallelCapableClassLoaderFixtureTest {

    /** A subclass of a registered loader is not registered itself. */
    private static final ClassLoader PLUGINS = new URLClassLoader(new URL[0]) { };

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "NonParallelCapableClassLoaderDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.NON_PARALLEL_CAPABLE_CLASSLOADER})
    void nonParallelCapableClassLoader() {
        reachable("nonParallelCapableClassLoaderDetector()", AsyncTestContext::nonParallelCapableClassLoaderDetector);

        // The hazard: each load locks the whole loader, so the threads wait for each other.
        var detector = AsyncTestContext.nonParallelCapableClassLoaderDetector();
        detector.enterLoad(PLUGINS);
        detector.exitLoad();
    }
}
