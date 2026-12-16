package se.deversity.asynctest.agent;

import com.example.agentfixture.SharedZipCloser;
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
 * The twin of {@link ZipCloseRaceWeavingTest}: both workers finish reading before either closes,
 * then both close. A ZipFile's close is idempotent, so the second is no teardown (#2180).
 */
@Tag("e2e")
class ZipCloseRaceWeavingSparesJoinedCloseTest {

    private static AsyncFindings findings;
    private static final SharedZipCloser BEAN = new SharedZipCloser();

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
    void readThenCloseTogether() throws Exception {
        BEAN.readThenCloseTogether();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("ConcurrentCloseRace").isEmpty(),
                    "SharedZipCloser.readThenCloseTogether closes only after both reads, and a ZipFile's "
                            + "close is idempotent, yet it was reported: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
