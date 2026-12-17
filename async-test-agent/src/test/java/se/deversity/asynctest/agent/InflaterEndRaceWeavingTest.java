package se.deversity.asynctest.agent;

import com.example.agentfixture.SharedInflaterEnder;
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
 * A shared {@code Inflater} used after another worker ended it, found through the real weaver with
 * nothing recorded (#2200): the shared-instance hooks the agent already weaves for an
 * {@code Inflater} bracket its operations and its {@code end()} for the close race too.
 *
 * <p>{@link InflaterEndRaceWeavingSparesJoinedEndTest} runs the fix in a class of its own.
 */
@Tag("e2e")
class InflaterEndRaceWeavingTest {

    private static AsyncFindings findings;
    private static final SharedInflaterEnder BEAN = new SharedInflaterEnder();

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
    void endWhileTheOtherInflates() throws Exception {
        BEAN.endWhileTheOtherInflates();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("ConcurrentCloseRace").toString().contains("Use after close"),
                    "SharedInflaterEnder.endWhileTheOtherInflates uses an Inflater another worker ended. "
                            + "Nothing was reported, so the woven setInput or end() did not reach "
                            + "the close race. Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
