package se.deversity.asynctest.agent;

import com.example.agentfixture.PriceBoard;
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
 * The correct twins of {@link UnmodifiableViewBackingMutationWeavingTest}: one lock, a copy, a list made for
 * it, and a list that was full before anybody else saw its view.
 */
@Tag("e2e")
class UnmodifiableViewBackingMutationSparesGuardedViewsTest {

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

    private final PriceBoard board = new PriceBoard();

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.UNMODIFIABLE_VIEW_BACKING_MUTATION)
    void theChangeAndTheReadTakeOneLock() {
        board.renamedAndListedUnderOneLock(Thread.currentThread().getName());
    }

    /** Another detector's to report, which would report it twice otherwise. */
    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.UNMODIFIABLE_VIEW_BACKING_MUTATION)
    void oneViewIsUsedByEverybody() {
        board.renamedAndReadThroughOnePart(Thread.currentThread().getName());
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.UNMODIFIABLE_VIEW_BACKING_MUTATION)
    void aCopyIsRead() {
        board.renamedWhileACopyIsRead(Thread.currentThread().getName());
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.UNMODIFIABLE_VIEW_BACKING_MUTATION)
    void theListIsMadeForIt() {
        board.renamedInAListMadeForIt(Thread.currentThread().getName());
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.UNMODIFIABLE_VIEW_BACKING_MUTATION)
    void theListWasFullBeforeItsViewWasHandedOver() throws InterruptedException {
        PriceBoard.filledAndThenListedElsewhere();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("UnmodifiableViewBackingMutation").isEmpty(),
                    "nothing read a list that somebody was changing: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
