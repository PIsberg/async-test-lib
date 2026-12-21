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
 * The twin of {@link FormatterCloseRaceWeavingTest}: both workers finish writing before either
 * closes, then both close, directly and through a {@code Closeable} helper. A {@code Formatter}'s close
 * has no effect once it is closed, so neither later one is a teardown (#2206).
 */
@Tag("e2e")
class FormatterCloseRaceWeavingSparesJoinedCloseTest {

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
    void writeThenCloseTogether() throws Exception {
        BEAN.writeThenCloseTogether();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("ConcurrentCloseRace").isEmpty(),
                    "SharedFormatterCloser closes only after both writes, yet it was reported: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
