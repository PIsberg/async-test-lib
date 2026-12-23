package se.deversity.asynctest.agent;

import com.example.agentfixture.OrderWorkers;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import java.util.concurrent.LinkedBlockingQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A pool its unbounded queue keeps at one thread, found through the real weaver with nothing recorded
 * (#2234). {@link UnreachableMaxPoolSizeSparesAGrowingPoolTest} runs the fix in a class of its own.
 */
@Tag("e2e")
class UnreachableMaxPoolSizeWeavingTest {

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

    @AsyncTest(threads = 2, invocations = 2, includes = DetectorType.UNREACHABLE_MAX_POOL_SIZE)
    void fourOrdersOnOneThread() throws InterruptedException {
        assertEquals(1, OrderWorkers.threadsForFourOrders(new LinkedBlockingQueue<>()),
                "premise: the pool may have four threads and has one");
    }

    @AfterAll
    static void verdict() {
        try {
            assertFalse(findings.violationsFrom("UnreachableMaxPoolSize").isEmpty(),
                    "three orders waited while the one thread was busy. Nothing was reported, so the woven execute "
                            + "or submit did not reach the detector: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
