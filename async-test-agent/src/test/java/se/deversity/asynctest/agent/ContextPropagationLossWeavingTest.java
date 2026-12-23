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
 * A pooled task that reads the MDC its submitter filled and finds it empty (#2187): the woven
 * {@code submit} carries the submitter's MDC on the task wrapper, and the woven {@code MDC.get}
 * inside the task is compared with it. {@code ContextPropagationLossSparesCopiedMdcTest} holds the twin.
 */
@Tag("e2e")
class ContextPropagationLossWeavingTest {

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
    void auditLosingTheMdc() throws Exception {
        bean.auditLosingTheMdc();
    }

    @AfterAll
    static void verdict() throws InterruptedException {
        try {
            assertFalse(findings.violationsFrom("AsyncContextPropagationLoss").isEmpty(),
                    "TenantAudit.auditLosingTheMdc puts tenantId in the MDC and audits on a pool whose worker never "
                            + "had it. Nothing was reported, so the woven submit did not carry the MDC on "
                            + "the task, or the woven MDC.get did not reach the detector. "
                            + "Findings were: " + findings.violations());
        } finally {
            findings.close();
            bean.close();
        }
    }
}
