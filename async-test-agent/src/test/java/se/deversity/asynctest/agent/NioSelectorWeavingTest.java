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
 * One selector's key set used from several threads, found through the real weaver with nothing
 * recorded (#2189).
 *
 * <p>{@link NioSelectorWeavingSparesGuardedLoopTest} runs the fix in a class of its own.
 */
@Tag("e2e")
class NioSelectorWeavingTest {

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
    void pollAndClearUnguarded() throws IOException {
        BEAN.pollAndClearUnguarded();
    }

    @AfterAll
    static void verdict() {
        try {
            assertFalse(findings.violationsFrom("NioSelectorConcurrency").isEmpty(),
                    "SharedSelectorLoop.pollAndClearUnguarded selects and clears one selector's "
                            + "key set from four threads with no lock in common. Nothing was "
                            + "reported, so the woven selectNow and selectedKeys did not reach "
                            + "AgentIoHooks. Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
