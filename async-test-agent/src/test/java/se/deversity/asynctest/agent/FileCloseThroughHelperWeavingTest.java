package se.deversity.asynctest.agent;

import com.example.agentfixture.SharedFileCloser;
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
 * {@link FileCloseRaceWeavingTest} with the file closed by a helper that takes any
 * {@code Closeable} (#2206). The call site names the interface, so no row of the close-race table
 * matches it; the close weaver that already hands such a receiver to the library reports it.
 * QuickFIX/J's {@code FileStore} closes its files this way.
 *
 * <p>{@link FileCloseRaceWeavingSparesJoinedCloseTest} closes both ways in its silent twin.
 */
@Tag("e2e")
class FileCloseThroughHelperWeavingTest {

    private static AsyncFindings findings;
    private static final SharedFileCloser BEAN = new SharedFileCloser();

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
    void closeThroughAHelperWhileTheOtherStores() throws Exception {
        BEAN.closeThroughAHelperWhileTheOtherStores();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("ConcurrentCloseRace").toString().contains("Use after close"),
                    "SharedFileCloser.closeThroughAHelperWhileTheOtherStores stores into a file another worker closed. "
                            + "Nothing was reported, so the Closeable.close() in the helper did not reach "
                            + "AgentCloseHooks. Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}