package se.deversity.asynctest.agent;

import com.example.agentfixture.TicketSales;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Swaps that expect a value and not the object that is there (#2332). Nothing is recorded: the atomics are woven.
 */
@Tag("e2e")
class AtomicReferenceValueIdentityCasWeavingTest {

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

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.ATOMIC_REFERENCE_VALUE_IDENTITY_CAS)
    void aNumberBoxedForTheCall() {
        assertFalse(SALES.sellByValue());
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.ATOMIC_REFERENCE_VALUE_IDENTITY_CAS)
    void anEqualText() {
        assertFalse(SALES.closeByValue("open"));
    }

    @AsyncTest(threads = 4, invocations = 5, includes = DetectorType.ATOMIC_REFERENCE_VALUE_IDENTITY_CAS)
    void withAStampAndAMark() {
        assertFalse(SALES.addByValue());
    }

    @AfterAll
    static void verdict() {
        try {
            var found = findings.violationsFrom("AtomicReferenceValueIdentityCas");
            String text = found.toString();
            assertEquals(3, found.size(), found::toString); // one report for each test, and two places in the last
            assertTrue(text.contains("an AtomicReference<Integer> at TicketSales.sellByValue("), text);
            assertTrue(text.contains("an AtomicReferenceArray<String> at TicketSales.closeByValue("), text);
            assertTrue(text.contains("an AtomicStampedReference<Long> at TicketSales.addByValue("), text);
            assertTrue(text.contains("an AtomicMarkableReference<Long> at TicketSales.addByValue("), text);
        } finally {
            findings.close();
        }
    }
}
