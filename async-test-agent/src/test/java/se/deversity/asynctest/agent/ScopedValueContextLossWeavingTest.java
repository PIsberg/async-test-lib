package se.deversity.asynctest.agent;

import com.example.agentfixture.ScopedTenantAudit;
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
 * A pooled task that reads a {@code ScopedValue} its submitter bound around the hand-off and finds
 * it unbound (#2187): the woven {@code where} tells the hand-off to ask about the scoped value, and
 * the woven {@code orElse} inside the task finds the default. Runs on JDK 25 and later.
 */
@Tag("e2e")
class ScopedValueContextLossWeavingTest {

    private static AsyncFindings findings;
    private static ScopedTenantAudit bean;
    private static ScopedValueFixture scoped;

    @BeforeAll
    static void attachWithCollectionWeaving() throws ReflectiveOperationException {
        assumeTrue(Runtime.version().feature() >= 25,
                "ScopedValue is final API from JDK 25; this JDK is " + Runtime.version());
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
        bean = new ScopedTenantAudit();
        scoped = ScopedValueFixture.define();
    }

    @AsyncTest(threads = 2, invocations = 3, includes = DetectorType.ASYNC_CONTEXT_PROPAGATION_LOSS)
    void auditUnderABinding() throws Throwable {
        scoped.runBound(Thread.currentThread().getName(), () -> {
            try {
                bean.audit(scoped::readTenant);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @AfterAll
    static void verdict() throws InterruptedException {
        if (findings == null) {
            return; // skipped below JDK 25
        }
        try {
            assertFalse(findings.violationsFrom("AsyncContextPropagationLoss").isEmpty(),
                    "the submitter bound the tenant around audit(), and the pooled task read it with orElse and got "
                            + "the default. Nothing was reported, so the woven where did not track the scoped "
                            + "value, or the woven orElse did not reach the detector. "
                            + "Findings were: " + findings.violations());
        } finally {
            findings.close();
            bean.close();
        }
    }
}
