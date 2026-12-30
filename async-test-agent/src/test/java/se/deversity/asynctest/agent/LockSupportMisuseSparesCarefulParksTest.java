package se.deversity.asynctest.agent;

import com.example.agentfixture.ParkedVisitor;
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
 * The correct twins of {@link LockSupportMisuseWeavingTest}: a park after the lock was released, and a loop that clears the
 * interrupt.
 */
@Tag("e2e")
class LockSupportMisuseSparesCarefulParksTest {

    private static AsyncFindings findings;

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

    private static final ParkedVisitor VISITOR = new ParkedVisitor();

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.LOCK_SUPPORT_MISUSE)
    void afterTheLock() {
        VISITOR.waitAfterTheLock();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.LOCK_SUPPORT_MISUSE)
    void throughAnInterrupt() {
        assertTrue(VISITOR.waitThroughAnInterrupt(), "it was remembered");
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("LockSupportMisuse").isEmpty(),
                    "nobody is kept out and nobody spins: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
