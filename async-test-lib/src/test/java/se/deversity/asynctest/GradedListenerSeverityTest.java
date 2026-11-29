package se.deversity.asynctest;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.WorkerSlot;
import se.deversity.asynctest.report.Violation;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The severity listeners see for a graded report is the one the failOn gate acted on (#1583).
 *
 * <p>The gate judges each grade's severity; listeners were handed the report's structured
 * severity, which {@code ThreadLeakDetector} fills with a MEDIUM fallback while its grades say
 * HIGH. So a leak that failed the build at {@code failOn = HIGH} read MEDIUM in the JSON report and
 * as a SARIF warning, and {@code AsyncFindings.assertReported("ThreadLeak", HIGH)} failed for it.
 */
class GradedListenerSeverityTest {

    @Test
    void aThreadLeakReachesListenersAtTheSeverityItsGradesCarry() throws Throwable {
        Thread[] leaked = new Thread[1];
        try (AsyncFindings findings = AsyncFindings.collect()) {
            try {
                AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(2)
                        .includes(new DetectorType[] {DetectorType.THREAD_LEAKS}).timeoutMs(60_000)
                        .licenseMockMode(true).build(), () -> {
                    if (WorkerSlot.current() == 0 && leaked[0] == null) {
                        Thread t = new Thread(() -> {
                            try {
                                Thread.sleep(30_000);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }, "leaked-by-the-body");
                        t.setDaemon(true);
                        leaked[0] = t;
                        t.start();
                        AsyncTestContext.threadLeakDetector().recordThreadStart(t, "leaked-by-the-body");
                    }
                });
            } catch (Throwable gateFailed) { // NOPMD - a failOn gate may fail the run; the findings are the result
                // the leak may fail the run; what the listeners saw is the assertion
            }
            List<Violation> found = findings.violationsFrom("ThreadLeak");
            assertFalse(found.isEmpty(), "the leaked thread was not reported");
            for (Violation violation : found) {
                assertEquals(IssueSeverity.HIGH, violation.severity(),
                        "the gate judges a thread leak HIGH; listeners must see the same: " + violation);
            }
        } finally {
            if (leaked[0] != null) {
                leaked[0].interrupt();
            }
        }
    }
}
