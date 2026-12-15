package se.deversity.asynctest.agent;

import com.example.agentfixture.ScopedTenantAudit;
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
 * The twin of {@code ScopedValueContextLossWeavingTest} (#2187): the task binds the tenant it
 * captured before reading it, as code that propagates a scoped value by hand does, and nothing is
 * reported. Runs on JDK 25 and later.
 */
@Tag("e2e")
class ScopedValueContextLossSparesRebindingTest {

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
    void auditRebindingInTheTask() throws Throwable {
        String tenant = Thread.currentThread().getName();
        scoped.runBound(tenant, () -> {
            try {
                bean.audit(() -> {
                    Object[] seen = new Object[1];
                    try {
                        scoped.runBound(tenant, () -> seen[0] = scoped.readTenant());
                    } catch (Throwable e) {
                        throw new IllegalStateException(e);
                    }
                    return seen[0];
                });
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
            assertTrue(findings.violationsFrom("AsyncContextPropagationLoss").isEmpty(),
                    "the task bound the tenant itself before reading it, yet a context loss was reported: the woven "
                            + "where inside the task did not mark the scoped value as the task's own. "
                            + "Findings were: " + findings.violations());
        } finally {
            findings.close();
            bean.close();
        }
    }
}
