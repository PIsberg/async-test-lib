package se.deversity.asynctest.agent;

import com.example.agentfixture.ReturnedAccessorReader;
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
 * A pooled connection read through its getter by the thread that returned it, found in the agent's
 * default mode, with no option set and nothing recorded (#2201): {@code PoolHandOffWeaver} weaves the
 * borrow and the return, and the accessor advice hands each getter and setter call to the pool feed
 * as a use. {@link PooledUseAfterReturnWeavingTest} pins the same bug with {@code fields=true}.
 *
 * <p>{@link DefaultModeUseAfterReturnSparesReadBeforeReturnTest} runs the fix in a class of its own,
 * since {@code selfAttach} is at-most-once per JVM.
 */
@Tag("e2e")
class DefaultModeUseAfterReturnTest {

    private static AsyncFindings findings;
    private static final ReturnedAccessorReader BEAN = new ReturnedAccessorReader(2);

    @BeforeAll
    static void attachInTheDefaultMode() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture");
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 2, invocations = 3, includes = DetectorType.POOLED_OBJECT_USE_AFTER_RETURN)
    void readAfterReturning() {
        BEAN.readAfterReturning();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("PooledObjectUseAfterReturn").toString().contains("Use after return"),
                    "ReturnedAccessorReader.readAfterReturning calls getRows() after returnObject. Nothing "
                            + "was reported in the default mode, so the woven borrow or return, or the "
                            + "accessor advice, did not reach AgentPoolHooks. Findings were: "
                            + findings.violations());
        } finally {
            findings.close();
        }
    }
}
