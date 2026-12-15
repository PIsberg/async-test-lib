package se.deversity.asynctest.agent;

import com.example.agentfixture.PaymentAttempts;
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
 * An attempt that writes the ledger it was handed after its {@code orTimeout} fired (#2186): the
 * woven {@code orTimeout} puts the deadline on the task the woven {@code supplyAsync} handed over,
 * and the woven {@code Map.merge} inside it is late.
 */
@Tag("e2e")
class DeadlineOutlivedMutationWeavingTest {

    private static AsyncFindings findings;
    private static final PaymentAttempts BEAN = new PaymentAttempts();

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

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true,fields=true");
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 2, invocations = 3, includes = DetectorType.DEADLINE_OUTLIVED_MUTATION)
    void chargeIgnoringTheDeadline() {
        BEAN.chargeIgnoringTheDeadline();
    }

    @AfterAll
    static void verdict() {
        try {
            assertTrue(findings.violations().stream()
                            .anyMatch(v -> v.detector().contains("DeadlineOutlivedMutation")),
                    "PaymentAttempts.chargeIgnoringTheDeadline lets an attempt bounded by a 2 ms orTimeout "
                            + "merge into the ledger it captured 40 ms later, after its caller gave up. "
                            + "Nothing was reported, so the woven orTimeout did not put a deadline on the "
                            + "task, or the woven merge did not reach it. Findings were: "
                            + findings.violations());
        } finally {
            findings.close();
        }
    }
}
