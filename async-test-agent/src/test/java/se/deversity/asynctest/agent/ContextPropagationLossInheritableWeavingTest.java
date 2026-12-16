package se.deversity.asynctest.agent;

import com.example.agentfixture.TenantAudit;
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
 * A pooled task that reads an {@code InheritableThreadLocal} its submitter set after the pool's worker
 * started (#2187): the woven {@code set} tells the submitting thread to carry it, and the woven
 * {@code get} inside the task finds nothing.
 */
@Tag("e2e")
class ContextPropagationLossInheritableWeavingTest {

    private static AsyncFindings findings;
    private static TenantAudit bean;

    @BeforeAll
    static void attachWithCollectionWeaving() throws ReflectiveOperationException {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        MdcTaskLeakWeavingTest.giveTheMdcAMemory();
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");
        findings = AsyncFindings.collect();
        bean = new TenantAudit();
    }

    @AsyncTest(threads = 2, invocations = 3, includes = DetectorType.ASYNC_CONTEXT_PROPAGATION_LOSS)
    void auditTrustingTheInheritable() throws Exception {
        bean.auditTrustingTheInheritable();
    }

    @AfterAll
    static void verdict() throws InterruptedException {
        try {
            assertFalse(findings.violationsFrom("AsyncContextPropagationLoss").isEmpty(),
                    "TenantAudit.auditTrustingTheInheritable sets an inheritable tenant and audits on a pool whose worker "
                            + "started before it. Nothing was reported, so the woven ThreadLocal.set or get "
                            + "did not reach the detector for an InheritableThreadLocal call site. "
                            + "Findings were: " + findings.violations());
        } finally {
            findings.close();
            bean.close();
        }
    }
}
