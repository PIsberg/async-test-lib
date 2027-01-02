package se.deversity.asynctest.agent;

import com.example.agentfixture.PooledScratchFinder;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The issue's reproduction (#1596), on the path users hit: an EventBus-style pool of scratch
 * objects kept in an array under the array's monitor, run by {@code @AsyncTest} with every detector
 * on and the agent weaving fields and collections. Every owner takes the scratch under the monitor
 * the previous one put it back under, so neither the scratch's plain fields nor its
 * {@code ArrayList} is written concurrently. Before, both {@code AtomicityValidator} and
 * {@code SharedCollectionDetector} reported them. The twin that keeps using a scratch after giving
 * it back is pinned in {@code GuardedArrayHandOffWeavingTest}.
 *
 * <p>Its own class, since {@code selfAttach} is at-most-once per JVM; {@code reuseForks=false} gives
 * it its own fork.
 */
@Tag("e2e")
class PooledHandOffAsyncTest {

    private static AsyncFindings findings;

    private PooledScratchFinder finder;

    @BeforeAll
    static void attach() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true,fields=true");
        findings = AsyncFindings.collect();
    }

    @BeforeEach
    void setUp() {
        finder = new PooledScratchFinder();
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 30_000)
    void find() {
        finder.find(String.class);
    }

    @AfterAll
    static void noPooledObjectWasReported() {
        try {
            assertTrue(findings != null, "the agent never attached");
            assertFalse(findings.violations().stream().anyMatch(v -> v.message().contains("Scratch")
                            || v.detector().contains("SharedCollection")),
                    "each owner took the scratch under the monitor the last one put it back under; "
                            + "reporting its fields or its list is the #1596 false positive: "
                            + findings.violations());
        } finally {
            if (findings != null) {
                findings.close();
            }
        }
    }
}
