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
 * An unmap with nothing ordering it after another thread's read of the mapping, found through the
 * real weaver with nothing recorded (#2191). The read ends long before the unmap in time, so nothing
 * unsafe runs; the finding is that no edge says it must.
 *
 * <p>{@link MappedBufferUnmapWeavingSparesJoinedReaderTest} runs the fix in a class of its own.
 */
@Tag("e2e")
class MappedBufferUnmapWeavingTest {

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
    void closeAfterAPause() throws Exception {
        BEAN.closeAfterAPause();
    }

    @AfterAll
    static void verdict() {
        try {
            assertFalse(findings.violationsFrom("MappedByteBufferLifecycleRace").isEmpty(),
                    "MappedSegmentCloser.closeAfterAPause unmaps the segment with nothing but a sleep "
                            + "after the reader's use. Nothing was reported, so the woven map, getInt or "
                            + "Unsafe.invokeCleaner (read through a slice) did not reach AgentIoHooks, or the unmap was judged "
                            + "ordered. Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
