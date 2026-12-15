package se.deversity.asynctest.agent;

import com.example.agentfixture.ListenerBus;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;


import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A listener from another class, taking its own lock, notified under the notifier's monitor, found
 * through the real weaver with nothing recorded (#2184).
 *
 * <p>{@link AlienCallWeavingSparesOpenCallTest} runs the fix in a class of its own.
 */
@Tag("e2e")
class AlienCallWeavingTest {

    private static AsyncFindings findings;
    private static final ListenerBus BEAN = new ListenerBus();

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

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.ALIEN_CALL_UNDER_LOCK)
    void publishUnderTheLock() {
        BEAN.publishUnderTheLock();
    }

    @AfterAll
    static void verdict() {
        try {
            assertFalse(findings.violationsFrom("AlienCallUnderLock").isEmpty(),
                    "ListenerBus.publishUnderTheLock calls an AuditTrail listener, which takes its own "
                            + "lock, while holding the bus's monitor. Nothing was reported, so the woven "
                            + "Consumer.accept did not open a callback frame or the listener's monitor "
                            + "never reached it. Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
