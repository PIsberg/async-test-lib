package se.deversity.asynctest.agent;

import com.example.agentfixture.ReturnedAccessorReader;
import com.example.agentfixture.ReturnedSessionCaller;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
 *
 * <p>A session used through an ordinary method is found the same way (#2207). Its twins stay silent:
 * one that names, compares and closes the session after returning it, one whose next lease the agent
 * does not see, and one whose lease another thread uses and returns.
 */
@Tag("e2e")
class DefaultModeUseAfterReturnTest {

    private static AsyncFindings findings;
    private static final ReturnedAccessorReader BUGGY = new ReturnedAccessorReader(2);
    private static final ReturnedAccessorReader FIXED = ReturnedAccessorReader.withSparedConnections(2);
    private static final ReturnedSessionCaller BUGGY_CALLER = new ReturnedSessionCaller(2);
    private static final ReturnedSessionCaller FIXED_CALLER = ReturnedSessionCaller.withSparedSessions(2);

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

    @AsyncTest(threads = 2, invocations = 3, includes = DetectorType.POOLED_OBJECT_USE_AFTER_RETURN)
    void queryAfterReturning() {
        BUGGY_CALLER.queryAfterReturning();
    }

    @AsyncTest(threads = 2, invocations = 3, includes = DetectorType.POOLED_OBJECT_USE_AFTER_RETURN)
    void queryBeforeReturning() {
        FIXED_CALLER.queryBeforeReturning();
    }

    @AsyncTest(threads = 2, invocations = 6, includes = DetectorType.POOLED_OBJECT_USE_AFTER_RETURN)
    void queryUnderALeaseTakenByMethodReference() {
        FIXED_CALLER.queryUnderALeaseTakenByMethodReference();
    }

    @AsyncTest(threads = 2, invocations = 6, includes = DetectorType.POOLED_OBJECT_USE_AFTER_RETURN)
    void queryOnAnotherThread() throws Exception {
        FIXED_CALLER.queryOnAnotherThread();
    }

    @AfterAll
    static void verdict() {
        try {
            String reported = findings.violationsFrom("PooledObjectUseAfterReturn").toString();
            assertTrue(reported.contains("pooled 'Conn@") && reported.contains("$Conn.getRows"),
                    "ReturnedAccessorReader.readAfterReturning calls getRows() after returnObject. No "
                            + "finding on a Conn names getRows in the default mode, so the woven borrow "
                            + "or return, or the accessor advice, did not reach AgentPoolHooks. "
                            + "Findings were: " + reported);
            assertFalse(reported.contains("'SparedConn@"),
                    "ReturnedAccessorReader.readBeforeReturning reads before returnObject, and the "
                            + "pool's reset inside returnObject is the pool's own write, yet a SparedConn "
                            + "was reported: " + reported);
            assertTrue(reported.contains("pooled 'Session@") && reported.contains("$Session.query"),
                    "ReturnedSessionCaller.queryAfterReturning calls query() after returnObject. No "
                            + "finding names it, so the hook at the method's entry did not reach "
                            + "AgentPoolHooks. Findings were: " + reported);
            assertFalse(reported.contains("'SparedSession@"),
                    "Each lease of a SparedSession is used only between its borrow and its return, on "
                            + "this thread or the one it was handed to; the pool's reset, a close, a "
                            + "toString and an equals are no use. One was reported: " + reported);
            assertFalse(reported.contains("$Session.execute"),
                    "query() calls execute() itself, so the finding names what the caller called: " + reported);
        } finally {
            findings.close();
        }
    }
}
