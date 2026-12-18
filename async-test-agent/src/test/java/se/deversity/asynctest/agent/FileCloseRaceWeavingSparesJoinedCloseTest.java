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
 * The twin of {@link FileCloseRaceWeavingTest}: both workers finish storing before either closes,
 * then both close. A RandomAccessFile's close is idempotent, so the second is no teardown (#2206).
 */
@Tag("e2e")
class FileCloseRaceWeavingSparesJoinedCloseTest {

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
    void storeThenCloseTogether() throws Exception {
        BEAN.storeThenCloseTogether();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("ConcurrentCloseRace").isEmpty(),
                    "SharedFileCloser.storeThenCloseTogether closes only after both stores, and the file's "
                            + "close is idempotent, yet it was reported: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}