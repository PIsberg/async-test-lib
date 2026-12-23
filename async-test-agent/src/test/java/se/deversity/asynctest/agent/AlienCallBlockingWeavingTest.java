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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A task from another class that sleeps under the dispatcher's monitor (#2184): the woven sleep is
 * charged to the frame the woven {@code Runnable.run} opened.
 */
@Tag("e2e")
class AlienCallBlockingWeavingTest {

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

    @AsyncTest(threads = 2, invocations = 3, includes = DetectorType.ALIEN_CALL_UNDER_LOCK)
    void pauseUnderTheLock() {
        BEAN.pauseUnderTheLock();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("AlienCallUnderLock").stream()
                            .anyMatch(v -> String.valueOf(v.attributes().get("report")).contains("Blocking call under a held lock")),
                    "ListenerBus.pauseUnderTheLock runs an AuditTrail task that sleeps while the bus's "
                            + "monitor is held. No blockingCall was reported, so the woven Thread.sleep "
                            + "did not reach the frame the woven Runnable.run opened. Findings were: "
                            + findings.violations());
        } finally {
            findings.close();
        }
    }
}
