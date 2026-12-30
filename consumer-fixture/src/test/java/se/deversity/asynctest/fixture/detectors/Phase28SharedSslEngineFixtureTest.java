package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.security.NoSuchAlgorithmException;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 28, executor, synchronizer and JDK service misuse: {@code SHARED_SSL_ENGINE}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records two
 * threads that wrap with one engine,
 * through the public recording API, and asserts in {@code @AfterAll} that the finding came back out
 * through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/14-synchronizers-and-executors.md} entry 175 for the
 * buggy-vs-fixed pair.
 */
class Phase28SharedSslEngineFixtureTest {

    private static final SSLEngine ENGINE = engine();

    private static SSLEngine engine() {
        try {
            return SSLContext.getDefault().createSSLEngine();
        } catch (NoSuchAlgorithmException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "SharedSslEngineDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.SHARED_SSL_ENGINE})
    void sharedSslEngine() {
        reachable("sharedSslEngineDetector()", AsyncTestContext::sharedSslEngineDetector);

        // The hazard: both threads wrap with one engine, and their records may be sent in either order.
        AsyncTestContext.sharedSslEngineDetector().recordWrap(ENGINE, "tls", Thread.currentThread());
    }
}
