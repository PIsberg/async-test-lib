package se.deversity.asynctest.agent;

import com.example.agentfixture.TicketSales;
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
 * The correct twins of {@link AtomicReferenceValueIdentityCasWeavingTest}: loops that expect the object they read, and lose to an equal number now
 * and then, and a swap that loses to another number.
 */
@Tag("e2e")
class AtomicReferenceValueIdentityCasSparesRetryLoopsTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void attachWithFieldWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true");
        findings = AsyncFindings.collect();
    }

    private static final TicketSales SALES = new TicketSales();

    @AsyncTest(threads = 8, invocations = 50, includes = DetectorType.ATOMIC_REFERENCE_VALUE_IDENTITY_CAS)
    void expectingTheObjectThatWasRead() {
        SALES.renumber();
    }

    @AsyncTest(threads = 8, invocations = 50, includes = DetectorType.ATOMIC_REFERENCE_VALUE_IDENTITY_CAS)
    void inTheLoopOfTheJdk() {
        SALES.renumberByFunction();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.ATOMIC_REFERENCE_VALUE_IDENTITY_CAS)
    void losingToAnotherNumber() {
        assertFalse(SALES.sellTheFirst());
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violationsFrom("AtomicReferenceValueIdentityCas").isEmpty(),
                    "each expects what it read, or another number: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
