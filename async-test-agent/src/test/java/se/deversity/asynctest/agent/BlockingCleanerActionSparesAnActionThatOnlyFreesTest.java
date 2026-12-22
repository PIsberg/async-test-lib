package se.deversity.asynctest.agent;

import com.example.agentfixture.NativePages;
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
 * The correct twins of {@link BlockingCleanerActionWeavingTest}: an action that only frees, one that
 * enters a {@code synchronized} method nobody holds (#2243), and one its owner runs through
 * {@code clean()}.
 */
@Tag("e2e")
class BlockingCleanerActionSparesAnActionThatOnlyFreesTest {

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

    /** Four threads: the first actions of a JVM load classes together, and block each other doing so (#2237). */
    @AsyncTest(threads = 4, invocations = 1, timeoutMs = 30_000, includes = DetectorType.BLOCKING_CLEANER_ACTION)
    void anActionThatOnlyFrees() throws InterruptedException {
        NativePages.freedAtOnce();
    }

    /** A {@code synchronized} method nobody else holds, entered by the action (#2243). */
    @AsyncTest(threads = 4, invocations = 1, timeoutMs = 30_000, includes = DetectorType.BLOCKING_CLEANER_ACTION)
    void anActionThatEntersAFreeSynchronizedMethod() throws InterruptedException {
        NativePages.freedThroughAFreeSynchronizedMethod();
    }

    @AsyncTest(threads = 2, invocations = 2, includes = DetectorType.BLOCKING_CLEANER_ACTION)
    void aPageItsOwnerCloses() {
        NativePages.closedByItsOwner();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("BlockingCleanerAction").isEmpty(),
                    "no Cleaner's thread was blocked: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
