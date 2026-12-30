package se.deversity.asynctest.agent;

import com.example.agentfixture.NativeWindow;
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
 * The correct twins of {@link CleanerSelfReferenceLeakWeavingTest}: an action that holds only the handle, and one that
 * lets go of the object once it is registered.
 */
@Tag("e2e")
class CleanerSelfReferenceLeakSparesFreeActionsTest {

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

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.CLEANER_SELF_REFERENCE_LEAK)
    void theActionHoldsTheHandle() {
        NativeWindow.openWithTheHandle();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.CLEANER_SELF_REFERENCE_LEAK)
    void theActionLetsGo() {
        NativeWindow.openAndLetGo();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("CleanerSelfReferenceLeak").isEmpty(),
                    "both windows can be collected: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
