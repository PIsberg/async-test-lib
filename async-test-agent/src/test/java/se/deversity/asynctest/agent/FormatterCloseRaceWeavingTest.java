package se.deversity.asynctest.agent;

import com.example.agentfixture.SharedFormatterCloser;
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
 * A shared {@code Formatter} written after another worker closed it, found through the real weaver
 * with nothing recorded (#2206). The write throws {@code FormatterClosedException}, which the writer
 * drops, so the line is lost without a failure.
 *
 * <p>{@link FormatterCloseRaceWeavingSparesJoinedCloseTest} runs the fix in a class of its own.
 */
@Tag("e2e")
class FormatterCloseRaceWeavingTest {

    private static AsyncFindings findings;
    private static final SharedFormatterCloser BEAN = new SharedFormatterCloser();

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
    void closeWhileTheOtherWrites() throws Exception {
        BEAN.closeWhileTheOtherWrites();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("ConcurrentCloseRace").toString().contains("Use after close"),
                    "SharedFormatterCloser.closeWhileTheOtherWrites writes through a formatter another worker closed. "
                            + "Nothing was reported, so the woven format() or close() did not reach "
                            + "AgentCloseHooks. Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}