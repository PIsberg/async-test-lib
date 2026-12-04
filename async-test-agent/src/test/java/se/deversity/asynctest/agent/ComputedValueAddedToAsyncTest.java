package se.deversity.asynctest.agent;

import com.example.agentfixture.ComputedValueCache;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The broken twin of {@code ComputedValueHandOffAsyncTest} (#1755): the value is still built inside
 * {@code ConcurrentHashMap.computeIfAbsent}, but every thread then adds to its {@code ArrayList}
 * with no lock. Getting the value from the map orders a thread after the build, not after the other
 * threads' adds, so the list must still be reported.
 *
 * <p>Its own class, since {@code selfAttach} is at-most-once per JVM; {@code reuseForks=false} gives
 * it its own fork.
 */
@Tag("e2e")
class ComputedValueAddedToAsyncTest {

    private static AsyncFindings findings;

    private ComputedValueCache cache;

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
        cache = new ComputedValueCache();
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true)
    void use() {
        cache.readAndAdd(0);
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings != null, "the agent never attached");
            assertTrue(findings.violations().stream().anyMatch(v -> v.detector().contains("SharedCollection")),
                    "every thread adds to the published list with no lock, which must be reported: "
                            + findings.violations());
        } finally {
            if (findings != null) {
                findings.close();
            }
        }
    }
}
