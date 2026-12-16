package se.deversity.asynctest.agent;

import com.example.agentfixture.PaymentAttempts;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The same attempt asks its bounded future before writing and stops once its caller gave up
 * (#2186): nothing it writes outlives the deadline, and its own scratch is never judged.
 */
@Tag("e2e")
class DeadlineOutlivedMutationWeavingSparesCheckedAttemptTest {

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
    void chargeCheckingTheDeadline() {
        BEAN.chargeCheckingTheDeadline();
    }

    @AfterAll
    static void verdict() {
        try {
            assertFalse(findings.violations().stream()
                            .anyMatch(v -> v.detector().contains("DeadlineOutlivedMutation")),
                    "PaymentAttempts.chargeCheckingTheDeadline asks its bounded future before writing and "
                            + "skips the write once the caller gave up, so no write outlived the deadline. "
                            + "Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
