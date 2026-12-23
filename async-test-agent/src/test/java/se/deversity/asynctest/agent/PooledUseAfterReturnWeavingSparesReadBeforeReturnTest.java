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
 * The twin of {@link PooledUseAfterReturnWeavingTest}: the read comes before the return. The pool's
 * own reset of the connection inside returnObject, on the returning thread, is the pool's and stays
 * silent (#2141, #2183).
 */
@Tag("e2e")
class PooledUseAfterReturnWeavingSparesReadBeforeReturnTest {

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
    void readBeforeReturning() {
        BEAN.readBeforeReturning();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("PooledObjectUseAfterReturn").isEmpty(),
                    "ReturnedConnectionReader.readBeforeReturning reads before it returns, and the only "
                            + "later write is the pool's reset inside returnObject, yet it was reported: "
                            + findings.violations());
        } finally {
            findings.close();
        }
    }
}
