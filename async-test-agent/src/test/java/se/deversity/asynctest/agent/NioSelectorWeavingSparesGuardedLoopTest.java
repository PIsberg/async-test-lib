package se.deversity.asynctest.agent;

import com.example.agentfixture.SharedSelectorLoop;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The negative half of {@link NioSelectorWeavingTest} (#2189): the same selector calls through the
 * same woven call sites, serialized by one monitor every caller shares.
 */
@Tag("e2e")
class NioSelectorWeavingSparesGuardedLoopTest {

    private static AsyncFindings findings;
    private static final SharedSelectorLoop BEAN = new SharedSelectorLoop();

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

    @AsyncTest(threads = 4, invocations = 3, includes = DetectorType.NIO_SELECTOR_CONCURRENCY)
    void pollAndClearGuarded() throws IOException {
        BEAN.pollAndClearGuarded();
    }

    @AfterAll
    static void verdict() {
        try {
            assertFalse(findings.violations().stream()
                            .anyMatch(v -> v.detector().contains("NioSelectorConcurrency")),
                    "SharedSelectorLoop.pollAndClearGuarded selects and clears only inside one "
                            + "monitor every caller shares. A finding here means the woven selector "
                            + "calls did not see the monitor on the woven lockset. Findings were: "
                            + findings.violations());
        } finally {
            findings.close();
        }
    }
}
