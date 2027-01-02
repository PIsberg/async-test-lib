package se.deversity.asynctest.agent;

import com.example.agentfixture.ConstantReferenceBean;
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
 * A method reference that a static initializer keeps in a constant is called during the run, by any thread (#2381).
 *
 * <p>A static initializer's own collection calls are left alone, since no other thread can see what it builds. The
 * whole method was skipped for that, and with it every reference in it, so {@code static final BiConsumer ADD =
 * List::add} hid each add made through it.
 */
@Tag("e2e")
class ConstantReferenceWeavingTest {

    private static AsyncFindings findings;

    /** Made once the agent is there: a class whose initializer ran before it keeps the references it made. */
    private static ConstantReferenceBean bean;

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
        bean = new ConstantReferenceBean();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.SHARED_COLLECTIONS)
    void addsThroughTheConstant() {
        bean.add();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.SHARED_COLLECTIONS)
    void addsThroughItUnderALock() {
        bean.addUnderTheLock();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.SHARED_COLLECTIONS)
    void readsWhatAnInitializerFilledThroughReferences() {
        ConstantReferenceBean.Names.has("one");
    }

    @AfterAll
    static void onlyTheUnguardedListIsReported() {
        try {
            String all = String.valueOf(findings.violations());
            assertTrue(all.contains("ArrayList"), "four threads add under no lock; findings were: " + all);
            assertFalse(all.contains("LinkedList"), "these adds are made under one monitor; findings were: " + all);
            assertFalse(all.contains("LinkedHashSet"), "filled while its class was initialized; findings were: " + all);
        } finally {
            findings.close();
        }
    }
}
