package se.deversity.asynctest.agent;

import com.example.agentfixture.StockOnALock;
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
 * The repaired twin of {@link IntrinsicMonitorOnSynchronizerWeavingTest}: the lock is only locked,
 * its condition only signalled, and the one {@code synchronized} block guards with a plain object.
 */
@Tag("e2e")
class IntrinsicMonitorOnSynchronizerSparesLockUseTest {

    private static AsyncFindings findings;
    private static final StockOnALock STOCK = new StockOnALock();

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

    @AsyncTest(threads = 2, invocations = 5, includes = DetectorType.INTRINSIC_MONITOR_ON_SYNCHRONIZER)
    void locksAreLockedAndMonitorsArePlain() {
        STOCK.reserve();
        STOCK.restock();
        STOCK.audit();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("IntrinsicMonitorOnSynchronizer").isEmpty(),
                    "every synchronizer was used through its own API: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
