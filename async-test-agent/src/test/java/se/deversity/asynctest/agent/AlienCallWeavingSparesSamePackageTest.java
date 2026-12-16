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
 * A task of the dispatcher's own package run under its monitor is not an alien call, even when it
 * takes another lock and lives in another class (#2184): only a target in another package opens a
 * callback frame. Caffeine runs its maintenance tasks under its eviction lock this way.
 */
@Tag("e2e")
class AlienCallWeavingSparesSamePackageTest {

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
    void tidyUnderTheLock() {
        BEAN.tidyUnderTheLock();
    }
    @AfterAll
    static void verdict() {
        try {
            assertFalse(findings.violations().stream()
                            .anyMatch(v -> v.detector().contains("AlienCallUnderLock")),
                    "ListenerBus.tidyUnderTheLock runs a BusTasks task, a class of the bus's own package, "
                            + "so it is not an alien callback. A finding means the woven Runnable.run "
                            + "opened a frame for the component's own code. Findings were: "
                            + findings.violations());
        } finally {
            findings.close();
        }
    }
}
