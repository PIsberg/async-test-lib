package se.deversity.asynctest.agent;

import com.example.agentfixture.ParkedVisitor;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Threads that park with a lock held, and one that spins on an interrupt (#2331). Nothing is recorded: the locks and
 * the parks are woven.
 */
@Tag("e2e")
class LockSupportMisuseWeavingTest {

    private static AsyncFindings findings;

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

    private static final ParkedVisitor VISITOR = new ParkedVisitor();

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.LOCK_SUPPORT_MISUSE)
    void insideASynchronizedMethod() {
        VISITOR.waitInASynchronizedMethod();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.LOCK_SUPPORT_MISUSE)
    void insideALockTheCallerTook() {
        VISITOR.waitWithTheLock();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.LOCK_SUPPORT_MISUSE)
    void deafToAnInterrupt() {
        assertTrue(VISITOR.spinOnAnInterrupt(), "the park left the interrupt set");
    }

    @AfterAll
    static void verdict() {
        try {
            var found = findings.violationsFrom("LockSupportMisuse");
            String text = found.toString();
            assertEquals(3, found.size(), found::toString);
            assertTrue(text.contains("ParkedVisitor.waitInASynchronizedMethod(") && text.contains("the monitor of a ParkedVisitor"), text);
            assertTrue(text.contains("ParkedVisitor.pause(") && text.contains("a ReentrantLock held"), text);
            assertTrue(text.contains("ParkedVisitor.spinOnAnInterrupt(") && text.contains("the loop around it spins"), text);
        } finally {
            findings.close();
        }
    }
}
