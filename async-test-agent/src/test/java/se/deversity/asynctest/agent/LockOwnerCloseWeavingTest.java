package se.deversity.asynctest.agent;

import com.example.agentfixture.ClosingQueryContext;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A lock released by closing the object that owns it is not a leak (#1986).
 *
 * <p>Chronicle Map's query context hands out a write lock and releases it in its own
 * {@code close()}: nothing calls {@code unlock()}, so every acquire looked leaked, and the run
 * reported 3,000 leaks per worker on code whose every update was right. The fixture has that
 * shape. Its update closes the context in a try-with-resources and must draw no leak; a context
 * whose lock is taken and never closed must still be reported, or the release credited at a close
 * would be hiding real leaks.
 */
@Tag("e2e")
class LockOwnerCloseWeavingTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void attachWithLockWeaving() {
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

    @AsyncTest(threads = 4, invocations = 25, detectAll = true)
    void entryUpdatedUnderTheContextsLock() {
        ClosingQueryContext.updateAnEntry();
    }

    @AsyncTest(threads = 2, invocations = 5, detectAll = true)
    void lockTakenAndItsContextNeverClosed() {
        ClosingQueryContext.Unclosed.takeAndForget();
    }

    @AfterAll
    static void onlyTheUnclosedContextLeaks() {
        try {
            assertFalse(leakReportedOn(ClosingQueryContext.EntryLock.class.getName()),
                    "every hold of the context's lock ended when the context closed; a leak here "
                            + "is the #1986 false positive. Findings were: " + findings.violations());
            assertTrue(leakReportedOn(ClosingQueryContext.Unclosed.EntryLock.class.getName()),
                    "the unclosed context's lock is never released and must still be reported. "
                            + "Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }

    /** {@return whether a lock-leak finding names {@code lockClass}} */
    private static boolean leakReportedOn(String lockClass) {
        return findings.violations().stream()
                .filter(v -> v.detector().contains("LockLeak"))
                .map(v -> v.message() + v.attributes())
                .anyMatch(m -> m.contains(lockClass));
    }
}
