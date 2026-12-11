package se.deversity.asynctest.agent;

import com.example.agentfixture.SharedClosingContext;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A lock its owner's {@code close()} released is not held afterwards, in the lockset and in the
 * lock order (#2097).
 *
 * <p>{@code LockLeakDetector} learned this in #1986; {@code HeldLocks} and
 * {@code LockOrderValidator} kept the hold until the round ended. With one lock object shared by
 * every worker, the kept hold made a write after the close look guarded by a lock nobody held,
 * which hides the race, and nested the next lock taken in it, which invents an inversion.
 */
@Tag("e2e")
class LockOwnerCloseLocksetWeavingTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void attachWithFieldAndLockWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true,collections=true");
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 4, invocations = 25, detectAll = true)
    void writeAfterTheContextClosed() {
        SharedClosingContext.writeAfterTheClose();
    }

    @AsyncTest(threads = 4, invocations = 25, detectAll = true)
    void gateTakenAfterTheContextClosed() {
        SharedClosingContext.gateAroundTheLockThenTheLockReleasedBeforeTheGate();
    }

    @AfterAll
    static void theCloseEndedTheHold() {
        try {
            assertTrue(findings.violations().stream()
                            .map(v -> v.message() + v.attributes())
                            .anyMatch(m -> m.contains("afterClose")),
                    "the write after the close holds nothing and races; a hold kept past the close "
                            + "reads it as guarded. Findings were: " + findings.violations());
            assertFalse(findings.violations().stream().anyMatch(v -> v.detector().contains("LockOrder")),
                    "the gate is taken after the lock was released, so only one order exists; an "
                            + "inversion here is the kept hold. Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
