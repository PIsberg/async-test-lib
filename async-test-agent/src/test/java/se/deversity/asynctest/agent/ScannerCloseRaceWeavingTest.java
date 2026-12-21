package se.deversity.asynctest.agent;

import com.example.agentfixture.SharedScannerCloser;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A shared {@code Scanner} read after another worker closed it, found through the real weaver with
 * nothing recorded (#2206). The read throws {@code IllegalStateException}, which the reader takes for
 * the end of its input, so the rest of it is never read.
 *
 * <p>{@link ScannerCloseRaceWeavingSparesJoinedCloseTest} runs the fix in a class of its own.
 */
@Tag("e2e")
class ScannerCloseRaceWeavingTest {

    private static AsyncFindings findings;
    private static final SharedScannerCloser BEAN = new SharedScannerCloser();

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

    @AsyncTest(threads = 2, invocations = 1, useVirtualThreads = false,
            includes = DetectorType.CONCURRENT_CLOSE_RACE)
    void closeWhileTheOtherReads() throws Exception {
        BEAN.closeWhileTheOtherReads();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("ConcurrentCloseRace").toString().contains("Use after close"),
                    "SharedScannerCloser.closeWhileTheOtherReads reads a scanner another worker closed. "
                            + "Nothing was reported, so the woven hasNextLine() or close() did not reach "
                            + "AgentCloseHooks. Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}