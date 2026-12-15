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
 * The negative half of {@link AlienCallWeavingTest} (#2184): the same listener, notified from a copy
 * after the bus's monitor was released.
 */
@Tag("e2e")
class AlienCallWeavingSparesOpenCallTest {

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
    void publishAfterTheLock() {
        BEAN.publishAfterTheLock();
    }

    @AfterAll
    static void verdict() {
        try {
            assertFalse(findings.violations().stream()
                            .anyMatch(v -> v.detector().contains("AlienCallUnderLock")),
                    "ListenerBus.publishAfterTheLock notifies its listener after releasing the bus's "
                            + "monitor, the open-call fix. A finding means a frame was opened with no "
                            + "lock held. Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
