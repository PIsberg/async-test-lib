package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.nio.ByteBuffer;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 27, resource lifecycle and I/O: {@code NIO_ASYNC_CHANNEL_CONCURRENCY}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records a second
 * write submitted while one is pending through the public recording API, and asserts in
 * {@code @AfterAll} that the finding came back out through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/13-lifecycle-and-io.md} entry 158 for the buggy-vs-fixed pair.
 */
class Phase27AsyncChannelFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "NioAsyncChannelConcurrencyDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 1, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.NIO_ASYNC_CHANNEL_CONCURRENCY})
    void nioAsyncChannelConcurrency() {
        reachable("nioAsyncChannelConcurrencyDetector()", AsyncTestContext::nioAsyncChannelConcurrencyDetector);

        // The hazard: a second write submitted on a socket channel while one is still pending.
        var detector = AsyncTestContext.nioAsyncChannelConcurrencyDetector();
        Object channel = new Object();
        detector.recordWrite(channel, ByteBuffer.allocate(8));
        detector.recordWrite(channel, ByteBuffer.allocate(8));
    }
}
