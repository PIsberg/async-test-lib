package se.deversity.asynctest.agent;

import com.example.agentfixture.NativeWindow;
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
 * A cleaning action that holds the object it is registered for (#2324), written in the three ways it is written.
 * Nothing is recorded: {@code Cleaner.register} is woven.
 */
@Tag("e2e")
class CleanerSelfReferenceLeakWeavingTest {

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
    void aLambdaThatReadsAField() {
        NativeWindow.openWithALambda();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.CLEANER_SELF_REFERENCE_LEAK)
    void aMethodReference() {
        NativeWindow.openWithAMethodReference();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.CLEANER_SELF_REFERENCE_LEAK)
    void anInnerClass() {
        NativeWindow.openWithAnInnerClass();
    }

    @AfterAll
    static void verdict() {
        try {
            var found = findings.violationsFrom("CleanerSelfReferenceLeak");
            String text = found.toString();
            assertEquals(3, found.size(), found::toString);
            assertTrue(text.contains("NativeWindow.registerLambda(") && text.contains("NativeWindow.openWithAMethodReference(")
                    && text.contains("NativeWindow.registerInnerClass("), "each names its register: " + text);
        } finally {
            findings.close();
        }
    }
}
