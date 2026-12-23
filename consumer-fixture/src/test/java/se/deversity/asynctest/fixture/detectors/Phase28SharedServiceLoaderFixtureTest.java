package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.nio.file.spi.FileSystemProvider;
import java.util.ServiceLoader;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 28, executor and synchronizer misuse: {@code SHARED_SERVICE_LOADER}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records one loader
 * used by every thread with the public recording API, and asserts in {@code @AfterAll} that the
 * finding came back out through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/14-synchronizers-and-executors.md} entry 166 for the
 * buggy-vs-fixed pair.
 */
class Phase28SharedServiceLoaderFixtureTest {

    private static final ServiceLoader<FileSystemProvider> LOADER = ServiceLoader.load(FileSystemProvider.class);

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "SharedServiceLoaderDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.SHARED_SERVICE_LOADER})
    void sharedServiceLoader() {
        reachable("sharedServiceLoaderDetector()", AsyncTestContext::sharedServiceLoaderDetector);

        // The hazard: every worker uses the one loader.
        AsyncTestContext.sharedServiceLoaderDetector().recordAccess(LOADER, "providers", "iterator");
    }
}
