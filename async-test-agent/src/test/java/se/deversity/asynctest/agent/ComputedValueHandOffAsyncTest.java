package se.deversity.asynctest.agent;

import com.example.agentfixture.ComputedValueCache;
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
 * A value built inside {@code ConcurrentHashMap.computeIfAbsent} and read by every thread, the shape
 * of Pebble's template cache (#1755), run by {@code @AsyncTest} with every detector on and the agent
 * weaving fields and collections. One thread fills the value's {@code ArrayList} while building it;
 * every other thread gets the value from the map afterwards, which orders its reads after those
 * writes. The twin that keeps adding to the list is {@code ComputedValueAddedToAsyncTest}.
 *
 * <p>Its own class, since {@code selfAttach} is at-most-once per JVM; {@code reuseForks=false} gives
 * it its own fork.
 */
@Tag("e2e")
class ComputedValueHandOffAsyncTest {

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
        cache.read(0);
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings != null, "the agent never attached");
            assertFalse(findings.violations().stream().anyMatch(v -> v.detector().contains("SharedCollection")),
                    "every reader got the value from the map that published it, after its list was "
                            + "filled; reporting the list is the #1755 false positive: "
                            + findings.violations());
        } finally {
            if (findings != null) {
                findings.close();
            }
        }
    }
}
