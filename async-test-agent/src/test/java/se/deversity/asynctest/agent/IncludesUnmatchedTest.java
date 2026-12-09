package se.deversity.asynctest.agent;

import com.example.agentfixture.PooledAccessorBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Pins that the agent tells the library which {@code includes=} entries wove nothing (#2044).
 *
 * <p>Two probes in the async-findings hunt ran with an {@code includes=} that did not name the
 * library under test, a sed rename and a copied pom, and both runs were clean and silent. The
 * runner names such an entry at the end of a run from what this test reads.
 *
 * <p>Separate class because {@code selfAttach} is at-most-once per JVM and this one needs its own
 * {@code includes=}.
 */
@Tag("e2e")
class IncludesUnmatchedTest {

    @BeforeAll
    static void attachWithATypo() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture;com.example.agentfixtrue");
    }

    @Test
    @DisplayName("an includes entry that names no loaded package is reported, a woven one is not")
    void aMisspeltIncludeIsReported() {
        // Loads and weaves a class under the correct entry.
        PooledAccessorBean.use(new PooledAccessorBean.Conn());

        assertEquals(List.of("com.example.agentfixtrue"), TelemetryRegistry.claimUnmatchedIncludes(),
                "the misspelt entry wove nothing and must be named; the correct one wove a class");
    }
}
