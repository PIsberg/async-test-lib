package se.deversity.asynctest.agent;

import com.example.agentfixture.ReturnedConnectionReader;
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
 * A pooled connection read by the thread that returned it, found through the real weaver with
 * nothing recorded (#2183).
 *
 * <p>{@link PooledUseAfterReturnWeavingSparesReadBeforeReturnTest} runs the fix in a class of its own.
 */
@Tag("e2e")
class PooledUseAfterReturnWeavingTest {

    private static AsyncFindings findings;
    private static final ReturnedConnectionReader BEAN = new ReturnedConnectionReader(2);

    @BeforeAll
    static void attachWithFieldWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true");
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
                    "ReturnedConnectionReader.readAfterReturning reads Conn.rows after returnObject. Nothing "
                            + "was reported, so the woven borrow, return or field read did not reach "
                            + "AgentPoolHooks. Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
