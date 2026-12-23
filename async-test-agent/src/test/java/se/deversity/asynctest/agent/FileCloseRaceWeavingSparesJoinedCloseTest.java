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
 * The second method resets the file under the lock its writers hold, which is the fix QuickFIX/J's
 * store would need.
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

    @AsyncTest(threads = 4, invocations = 50, useVirtualThreads = false,
            includes = DetectorType.CONCURRENT_CLOSE_RACE)
    void resetOrStoreUnderTheLock() throws Exception {
        BEAN.resetOrStoreUnderTheLock();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("ConcurrentCloseRace").isEmpty(),
                    "SharedFileCloser closes only after both stores, or under the lock its writers hold, "
                            + "yet it was reported: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}