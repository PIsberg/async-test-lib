package se.deversity.asynctest.agent;

import com.example.agentfixture.TenantAudit;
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
 * The twin of {@code ContextPropagationLossWeavingTest} (#2187): the task sets the submitter's MDC copy
 * before reading it, as a propagating executor wrapper does, and nothing is reported.
 */
@Tag("e2e")
class ContextPropagationLossSparesCopiedMdcTest {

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
    void auditCopyingTheMdc() throws Exception {
        bean.auditCopyingTheMdc();
    }

    @AfterAll
    static void verdict() throws InterruptedException {
        try {
            assertTrue(findings.violationsFrom("AsyncContextPropagationLoss").isEmpty(),
                    "TenantAudit.auditCopyingTheMdc copies the MDC into the task before reading it, yet a context loss "
                            + "was reported: the woven MDC.setContextMap did not mark the task's MDC as its own. "
                            + "Findings were: " + findings.violations());
        } finally {
            findings.close();
            bean.close();
        }
    }
}
