package se.deversity.asynctest.fixture.detectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;

import java.nio.ByteBuffer;
import java.nio.file.Path;

import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.assertAllReported;
import static se.deversity.asynctest.fixture.detectors.DetectorFixtureSupport.reachable;

/**
 * Phase 27, resource lifecycle and I/O: {@code MAPPED_BYTE_BUFFER_LIFECYCLE_RACE}.
 *
 * <p>The fixture proves the detector is reachable from the published artifact, records a buffer
 * used after its mapping was unmapped through the public recording API, and asserts in
 * {@code @AfterAll} that the finding came back out through {@link AsyncFindings}.
 *
 * <p>See {@code docs/detector-catalog/13-lifecycle-and-io.md} entry 159 for the buggy-vs-fixed pair.
 */
class Phase27MappedBufferFixtureTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void collectFindings() {
        findings = AsyncFindings.collect();
    }

    @AfterAll
    static void everyFedDetectorReported() {
        try {
            assertAllReported(findings, "MappedByteBufferLifecycleRaceDetector");
        } finally {
            findings.close();
        }
    }

    @AsyncTest(threads = 1, invocations = 1, timeoutMs = 30_000, licenseMockMode = true,
               includes = {DetectorType.MAPPED_BYTE_BUFFER_LIFECYCLE_RACE})
    void mappedByteBufferLifecycleRace() {
        reachable("mappedByteBufferLifecycleRaceDetector()", AsyncTestContext::mappedByteBufferLifecycleRaceDetector);

        // The hazard: a buffer used after its mapping was unmapped (recorded, never performed).
        var detector = AsyncTestContext.mappedByteBufferLifecycleRaceDetector();
        ByteBuffer mapping = ByteBuffer.allocateDirect(64);
        detector.recordMapped(Path.of("fixture-segment.log"), mapping, 0);
        detector.recordUnmap(mapping);
        detector.recordAccess(mapping);
    }
}
