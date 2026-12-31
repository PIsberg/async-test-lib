package se.deversity.asynctest.agent;

import com.example.agentfixture.RateCaches;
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
 * The correct twins of {@link ConcurrentMapBlockingComputeWeavingTest}: a value fetched before the call,
 * a future stored by the function, a function that stays in memory, and a map without bin locks.
 */
@Tag("e2e")
class ConcurrentMapBlockingComputeSparesCachesThatLoadOutsideTest {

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

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE)
    void theValueIsFetchedFirst() {
        RateCaches.fetchedBefore();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE)
    void theFunctionStoresAFuture() {
        RateCaches.fetchedByAFuture();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE)
    void theFunctionStaysInMemory() {
        RateCaches.rememberedInMemory();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE)
    void aSortedMapLocksNoBin() {
        RateCaches.fetchedInASortedMap();
    }

    @AsyncTest(threads = 4, invocations = 5, useVirtualThreads = false,
            includes = DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE)
    void theFunctionEntersABlockOfItsOwn() {
        RateCaches.countedInCompute();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.CONCURRENT_MAP_BLOCKING_COMPUTE)
    void theFunctionEntersWhatNobodyElseHoldsOnAVirtualThread() {
        RateCaches.countedInCompute();
        RateCaches.bookedInALedgerOfItsOwn();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("ConcurrentMapBlockingCompute").isEmpty(),
                    "no bin was locked while anyone waited: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
