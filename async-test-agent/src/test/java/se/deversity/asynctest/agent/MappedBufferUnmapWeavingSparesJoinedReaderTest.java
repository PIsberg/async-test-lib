package se.deversity.asynctest.agent;

import com.example.agentfixture.MappedSegmentCloser;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;


import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The negative half of {@link MappedBufferUnmapWeavingTest} (#2191): the closer waits for the
 * reader's latch before the cleaner runs, so the woven latch orders the unmap after the read.
 */
@Tag("e2e")
class MappedBufferUnmapWeavingSparesJoinedReaderTest {

    private static AsyncFindings findings;
    private static final MappedSegmentCloser BEAN = new MappedSegmentCloser();

    @BeforeAll
    static void attachWithCollectionWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 2, invocations = 1, includes = DetectorType.MAPPED_BYTE_BUFFER_LIFECYCLE_RACE)
    void closeAfterTheReaderFinished() throws Exception {
        BEAN.closeAfterTheReaderFinished();
    }

    @AfterAll
    static void verdict() {
        try {
            assertFalse(findings.violations().stream()
                            .anyMatch(v -> v.detector().contains("MappedByteBufferLifecycleRace")),
                    "MappedSegmentCloser.closeAfterTheReaderFinished unmaps only after the reader's "
                            + "latch, which orders the unmap after the read. A finding here means the "
                            + "woven CountDownLatch edge did not reach the unmap. Findings were: "
                            + findings.violations());
        } finally {
            findings.close();
        }
    }
}
