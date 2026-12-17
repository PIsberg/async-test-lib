package se.deversity.asynctest.agent;

import com.example.agentfixture.ReturnedAccessorReader;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.report.Violation;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A pooled connection read through its getter by the thread that returned it, found in the agent's
 * default mode, with no option set and nothing recorded (#2201): {@code PoolHandOffWeaver} weaves the
 * borrow and the return, and the accessor advice hands each getter and setter call to the pool feed
 * as a use. {@link PooledUseAfterReturnWeavingTest} pins the same bug with {@code fields=true}.
 *
 * <p>The fix runs in the same JVM on {@code SparedConn}s, so its silence is judged in a run whose
 * weaving the bug's finding proves live: the pool's reset of each returned connection, a setter call
 * inside {@code returnObject}, must not read as a use.
 */
@Tag("e2e")
class DefaultModeUseAfterReturnTest {

    private static AsyncFindings findings;
    private static final ReturnedAccessorReader BUGGY = new ReturnedAccessorReader(2);
    private static final ReturnedAccessorReader FIXED = ReturnedAccessorReader.withSparedConnections(2);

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
        BUGGY.readAfterReturning();
    }

    @AsyncTest(threads = 2, invocations = 3, includes = DetectorType.POOLED_OBJECT_USE_AFTER_RETURN)
    void readBeforeReturning() {
        FIXED.readBeforeReturning();
    }

    @AfterAll
    static void verdict() {
        try {
            List<Violation> reported = findings.violationsFrom("PooledObjectUseAfterReturn");
            assertTrue(reported.stream().anyMatch(v -> pooled(v).startsWith("Conn")
                            && String.valueOf(v.attributes().get("operation")).contains("getRows")),
                    "ReturnedAccessorReader.readAfterReturning calls getRows() after returnObject. No "
                            + "finding on a Conn names getRows in the default mode, so the woven borrow "
                            + "or return, or the accessor advice, did not reach AgentPoolHooks. "
                            + "Findings were: " + reported);
            assertTrue(reported.stream().noneMatch(v -> pooled(v).startsWith("SparedConn")),
                    "ReturnedAccessorReader.readBeforeReturning reads before returnObject, and the "
                            + "pool's reset inside returnObject is the pool's own write, yet a SparedConn "
                            + "was reported: " + reported);
        } finally {
            findings.close();
        }
    }

    private static String pooled(Violation violation) {
        return String.valueOf(violation.attributes().get("pooled"));
    }
}
