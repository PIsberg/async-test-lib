package se.deversity.asynctest.agent;

import com.example.agentfixture.OrderAudit;
import com.example.agentfixture.OrderDesks;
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
 * Futures completed with a lock held, found through the real weaver with nothing recorded (#2327).
 * {@link CompletableFutureCompleteUnderLockSparesOpenCompletionsTest} runs the correct twins in a class
 * of its own.
 */
@Tag("e2e")
class CompletableFutureCompleteUnderLockWeavingTest {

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

    private final OrderAudit audit = new OrderAudit();

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK)
    void theAuditTakesItsLockInTheBlock() {
        OrderDesks.confirmedInsideTheBlock(audit);
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK)
    void theMailWaitsUnderTheLock() {
        OrderDesks.failedUnderTheLock(audit);
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK)
    void someoneElsesFunctionRunsInTheMethod() {
        OrderDesks.confirmedInASynchronizedMethod(audit);
    }

    @AfterAll
    static void verdict() {
        try {
            var found = findings.violationsFrom("CompletableFutureCompleteUnderLock");
            assertEquals(3, found.size(), found::toString);
            String text = found.toString();
            assertTrue(text.contains("CompletableFuture.complete at OrderDesks.confirmedInsideTheBlock")
                    && text.contains("It took a ReentrantLock at OrderAudit.note"), text);
            assertTrue(text.contains("CompletableFuture.completeExceptionally at OrderDesks.failedUnderTheLock")
                    && text.contains("It ran Thread.sleep at OrderAudit.mail"), text);
            assertTrue(text.contains("CompletableFuture.complete at OrderDesks.confirmedInASynchronizedMethod")
                    && text.contains("Whatever that function does"), text);
        } finally {
            findings.close();
        }
    }
}
