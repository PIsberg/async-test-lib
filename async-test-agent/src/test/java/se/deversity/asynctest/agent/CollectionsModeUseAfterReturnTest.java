package se.deversity.asynctest.agent;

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
 * {@link DefaultModeUseAfterReturnTest}'s session with {@code collections=true} (#2207). That option
 * weaves the pool calls through {@code FieldAccessWeaver} instead of {@code PoolHandOffWeaver} and
 * still weaves no field access, so a call of an ordinary method has to count as a use there too.
 */
@Tag("e2e")
class CollectionsModeUseAfterReturnTest {

    private static AsyncFindings findings;
    private static final ReturnedSessionCaller BUGGY = new ReturnedSessionCaller(2);
    private static final ReturnedSessionCaller FIXED = ReturnedSessionCaller.withSparedSessions(2);

    @BeforeAll
    static void attachWithCollections() {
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

    @AsyncTest(threads = 2, invocations = 3, includes = DetectorType.POOLED_OBJECT_USE_AFTER_RETURN)
    void queryAfterReturning() {
        BUGGY.queryAfterReturning();
    }

    @AsyncTest(threads = 2, invocations = 3, includes = DetectorType.POOLED_OBJECT_USE_AFTER_RETURN)
    void queryBeforeReturning() {
        FIXED.queryBeforeReturning();
    }

    @AsyncTest(threads = 2, invocations = 6, includes = DetectorType.POOLED_OBJECT_USE_AFTER_RETURN)
    void queryUnderALeaseTakenByMethodReference() {
        FIXED.queryUnderALeaseTakenByMethodReference();
    }

    @AsyncTest(threads = 2, invocations = 6, includes = DetectorType.POOLED_OBJECT_USE_AFTER_RETURN)
    void queryOnAnotherThread() throws Exception {
        FIXED.queryOnAnotherThread();
    }

    @AfterAll
    static void verdict() {
        try {
            String reported = findings.violationsFrom("PooledObjectUseAfterReturn").toString();
            assertTrue(reported.contains("pooled 'Session@") && reported.contains("$Session.query"),
                    "query() ran after returnObject and no finding names it: " + reported);
            assertFalse(reported.contains("'SparedSession@"),
                    "each lease is used only between its borrow and its return, yet one was reported: " + reported);
        } finally {
            findings.close();
        }
    }
}
