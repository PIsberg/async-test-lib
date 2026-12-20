package se.deversity.asynctest.agent;

import com.example.agentfixture.OrderWorkers;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import java.util.concurrent.ArrayBlockingQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The fix of {@link UnreachableMaxPoolSizeWeavingTest}: the same pool on a queue with a bound.
 */
@Tag("e2e")
class UnreachableMaxPoolSizeSparesAGrowingPoolTest {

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
    void fourOrdersOnThreeThreads() throws InterruptedException {
        assertEquals(3, OrderWorkers.threadsForFourOrders(new ArrayBlockingQueue<>(1)),
                "premise: one order waits and the pool grew for the others");
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("UnreachableMaxPoolSize").isEmpty(),
                    "the pool grew when its queue was full: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
