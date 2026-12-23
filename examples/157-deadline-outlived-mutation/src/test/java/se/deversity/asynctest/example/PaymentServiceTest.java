package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.DeadlineOutlivedMutationDetector;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.example.service.PaymentService;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Test for PaymentService.
 *
 * ========================================================================
 * DETECTOR: DeadlineOutlivedMutationDetector
 *           (DetectorType.DEADLINE_OUTLIVED_MUTATION)
 * ========================================================================
 *
 * orTimeout gives up on the caller's behalf; the attempt keeps running.
 * The caller retries, and the timed-out attempt finishes later and
 * writes the ledger anyway. The order is charged twice and nothing
 * throws.
 *
 * THE BUG:
 *   - an attempt that writes without checking whether its caller still
 *     waits for it
 *
 * THE FIX:
 *   - check the bounded future (or a flag, or the interrupt from
 *     cancel(true)) before writing, and key the write by order id
 */
class PaymentServiceTest {

    private static PaymentService.Probe recording(DeadlineOutlivedMutationDetector d) {
        return new PaymentService.Probe() {
            @Override
            public void bounded(CompletableFuture<?> bounded, Object attempt) {
                d.watch(bounded, attempt);
            }

            @Override
            public void writing(Object attempt) {
                d.recordMutation(attempt, "ledger");
            }
        };
    }

    // -----------------------------------------------------------------------
    // Part 1: the bug. The first attempt outlives orTimeout and still writes.
    // -----------------------------------------------------------------------

    @Test
    void timedOutAttempt_chargesBesideTheRetry() {
        var detector = new DeadlineOutlivedMutationDetector();
        var payments = PaymentService.zombieAttempts(recording(detector));
        payments.charge("order-1", 20);

        assertEquals(2, payments.ledger().size(), "charged twice");
        var report = detector.analyze();
        assertEquals(1, report.structuredViolations.size(), report::toString);
        assertEquals(IssueSeverity.HIGH, report.structuredViolations.get(0).severity());
        assertEquals("ledger", report.structuredViolations.get(0).attributes().get("target"));
    }

    // -----------------------------------------------------------------------
    // Part 2: the fix. The attempt checks its deadline and writes nothing.
    // -----------------------------------------------------------------------

    @Test
    void cooperativeAttempt_isSilent() {
        var detector = new DeadlineOutlivedMutationDetector();
        var payments = PaymentService.cooperativeAttempts(recording(detector));
        payments.charge("order-1", 20);

        assertEquals(1, payments.ledger().size(), "charged once");
        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    // -----------------------------------------------------------------------
    // Part 3: an attempt that beats its deadline is not a finding, whatever
    // it writes.
    // -----------------------------------------------------------------------

    @Test
    void attemptInTime_isSilent() {
        var detector = new DeadlineOutlivedMutationDetector();
        Object attempt = new Object();
        detector.watch(CompletableFuture.completedFuture("receipt"), attempt);
        detector.recordMutation(attempt, "ledger");

        assertFalse(detector.analyze().hasIssues());
    }

    // -----------------------------------------------------------------------
    // Part 4: under the runner. Every worker charges through a cooperative
    // service; failOn = HIGH fails the test on a finding, so switching to
    // PaymentService.zombieAttempts turns it red.
    // -----------------------------------------------------------------------

    @AsyncTest(threads = 4, invocations = 5, timeoutMs = 30_000,
               includes = DetectorType.DEADLINE_OUTLIVED_MUTATION, failOn = FailOn.HIGH)
    void chargesUnderTheRunner() {
        var payments = PaymentService.cooperativeAttempts(new PaymentService.Probe() {
            @Override
            public void bounded(CompletableFuture<?> bounded, Object attempt) {
                AsyncTestContext.deadlineOutlivedMutationDetector().watch(bounded, attempt);
            }

            @Override
            public void writing(Object attempt) {
                AsyncTestContext.deadlineOutlivedMutationDetector().recordMutation(attempt, "ledger");
            }
        });
        payments.charge("order-" + Thread.currentThread().threadId(), 10);
    }
}
