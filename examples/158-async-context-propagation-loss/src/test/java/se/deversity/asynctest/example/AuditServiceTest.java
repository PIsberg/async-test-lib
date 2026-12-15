package se.deversity.asynctest.example;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.AsyncContextPropagationLossDetector;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.example.service.AuditService;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Test for AuditService.
 *
 * ========================================================================
 * DETECTOR: AsyncContextPropagationLossDetector
 *           (DetectorType.ASYNC_CONTEXT_PROPAGATION_LOSS)
 * ========================================================================
 *
 * A request thread binds its tenant in a ThreadLocal (or MDC) and hands an
 * audit task to a pool. The context does not travel: the pool thread reads
 * null, and the audit line goes out with no tenant, or with the default
 * one. Nothing throws.
 *
 * THE BUG:
 *   - executor.submit(task) with the task reading a ThreadLocal or MDC
 *
 * THE FIX:
 *   - capture the context at submission and restore it around the task
 *     (a propagating executor wrapper), or pass it as an argument
 */
class AuditServiceTest {

    private static final ExecutorService POOL = Executors.newFixedThreadPool(2);

    @AfterAll
    static void stopPool() {
        POOL.shutdownNow();
    }

    private static AuditService.Probe recording(AsyncContextPropagationLossDetector d) {
        return new AuditService.Probe() {
            @Override
            public void handingOff(Object handOff) {
                d.recordThreadLocalHandOff(handOff, "tenant", AuditService.TENANT);
            }

            @Override
            public void reading(Object handOff) {
                d.recordThreadLocalRead(handOff, "tenant", AuditService.TENANT);
            }
        };
    }

    private static void asTenant(String tenant, Runnable request) {
        AuditService.TENANT.set(tenant);
        try {
            request.run();
        } finally {
            AuditService.TENANT.remove();
        }
    }

    // -----------------------------------------------------------------------
    // Part 1: the bug. The audit line goes out with no tenant.
    // -----------------------------------------------------------------------

    @Test
    void plainHandOff_losesTheTenant() {
        var detector = new AsyncContextPropagationLossDetector();
        var audit = AuditService.plain(POOL, recording(detector));
        asTenant("acme", () -> audit.audit("login"));

        assertEquals(List.of("null:login"), List.copyOf(audit.lines()));
        var report = detector.analyze();
        assertEquals(1, report.structuredViolations.size(), report::toString);
        assertEquals("contextLost", report.structuredViolations.get(0).attributes().get("issue"));
        assertEquals(IssueSeverity.HIGH, report.structuredViolations.get(0).severity());
    }

    // -----------------------------------------------------------------------
    // Part 2: the fix. The wrapper restores the tenant around the task.
    // -----------------------------------------------------------------------

    @Test
    void propagatingHandOff_isSilent() {
        var detector = new AsyncContextPropagationLossDetector();
        var audit = AuditService.propagating(POOL, recording(detector));
        asTenant("acme", () -> audit.audit("login"));

        assertEquals(List.of("acme:login"), List.copyOf(audit.lines()));
        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    // -----------------------------------------------------------------------
    // Part 3: a request with no tenant has nothing to lose, so nothing is
    // reported, whatever the task reads.
    // -----------------------------------------------------------------------

    @Test
    void noTenantBound_isSilent() {
        var detector = new AsyncContextPropagationLossDetector();
        AuditService.plain(POOL, recording(detector)).audit("health-check");

        assertFalse(detector.analyze().hasIssues());
    }

    // -----------------------------------------------------------------------
    // Part 4: under the runner. Every worker audits as its own tenant through
    // the propagating service; failOn = HIGH fails the test on a finding, so
    // switching to AuditService.plain turns it red.
    // -----------------------------------------------------------------------

    private static final AuditService SHARED = AuditService.propagating(POOL, new AuditService.Probe() {
        @Override
        public void handingOff(Object handOff) {
            AsyncTestContext.asyncContextPropagationLossDetector()
                    .recordThreadLocalHandOff(handOff, "tenant", AuditService.TENANT);
        }

        @Override
        public void reading(Object handOff) {
            AsyncTestContext.asyncContextPropagationLossDetector()
                    .recordThreadLocalRead(handOff, "tenant", AuditService.TENANT);
        }
    });

    @AsyncTest(threads = 4, invocations = 25, timeoutMs = 30_000,
               includes = DetectorType.ASYNC_CONTEXT_PROPAGATION_LOSS, failOn = FailOn.HIGH)
    void auditsUnderTheRunner() {
        asTenant("tenant-" + Thread.currentThread().threadId(), () -> SHARED.audit("request"));
    }
}
