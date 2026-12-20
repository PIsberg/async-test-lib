package se.deversity.asynctest.agent;

import com.example.agentfixture.StockOnALock;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A {@code ReentrantLock} used through its monitor beside its own API, found through the real weaver
 * with nothing recorded and without {@code fields=true} (#2231).
 *
 * <p>{@link IntrinsicMonitorOnSynchronizerSparesLockUseTest} runs the fix in a class of its own.
 */
@Tag("e2e")
class IntrinsicMonitorOnSynchronizerWeavingTest {

    private static AsyncFindings findings;
    private static final StockOnALock STOCK = new StockOnALock();
    private static final StockOnALock ANNOUNCED = new StockOnALock();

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

    @AsyncTest(threads = 2, invocations = 2, includes = DetectorType.INTRINSIC_MONITOR_ON_SYNCHRONIZER)
    void restockOnTheMonitorBesideReserve() {
        STOCK.reserve();
        STOCK.restockOnTheMonitor();
    }

    @AsyncTest(threads = 2, invocations = 1, includes = DetectorType.INTRINSIC_MONITOR_ON_SYNCHRONIZER)
    void notifyAllOnTheCondition() {
        assertThrows(IllegalMonitorStateException.class, ANNOUNCED::announceOnTheMonitor);
    }

    @AfterAll
    static void verdict() {
        try {
            String found = findings.violationsFrom("IntrinsicMonitorOnSynchronizer").toString();
            assertTrue(found.contains("through its own API"),
                    "StockOnALock synchronizes on a lock it also locks. Nothing was reported, so the woven "
                            + "monitor entry or the lock calls did not reach the detector: " + findings.violations());
            assertTrue(found.contains("Object.notifyAll called without holding its monitor"),
                    "StockOnALock notifies a Condition whose monitor it does not hold: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
