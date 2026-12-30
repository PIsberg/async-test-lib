package se.deversity.asynctest.agent;

import com.example.agentfixture.PriceBoard;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A live view read while another thread changes the collection behind it, fed by the woven calls alone (#2323). The
 * views are made in a constructor, and no hook is told so.
 */
@Tag("e2e")
class UnmodifiableViewBackingMutationWeavingTest {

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
    void anUnmodifiableListIsReadWhileItsListChanges() {
        board.renamedWhileListed(Thread.currentThread().getName());
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.UNMODIFIABLE_VIEW_BACKING_MUTATION)
    void aSubListIsReadWhileItsListChanges() {
        board.renamedWhileAPartIsRead(Thread.currentThread().getName());
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.UNMODIFIABLE_VIEW_BACKING_MUTATION)
    void anUnmodifiableMapIsReadWhileItsMapChanges() {
        board.repricedWhileListed((int) Thread.currentThread().threadId());
    }

    @AfterAll
    static void verdict() {
        try {
            var found = findings.violationsFrom("UnmodifiableViewBackingMutation");
            assertEquals(3, found.size(), found::toString);
            for (String view : List.of("Collections.unmodifiableList", "Collections.unmodifiableMap", "List.subList")) {
                assertTrue(found.toString().contains("get through " + view + " on thread"), view + ": " + found);
            }
            assertTrue(found.toString().contains("PriceBoard.java"), "each names its places: " + found);
        } finally {
            findings.close();
        }
    }
}
