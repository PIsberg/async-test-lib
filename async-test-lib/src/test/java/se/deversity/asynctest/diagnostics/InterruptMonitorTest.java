package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for InterruptMonitor.
 */
public class InterruptMonitorTest {

    /**
     * #1364: reset() exists so an instance can serve the next run. A handler location the agent
     * handed over before the reset must be reported again when it runs again after it.
     */
    @Test
    void aSwallowingHandlerIsReportedAgainAfterReset() {
        InterruptMonitor monitor = new InterruptMonitor();
        monitor.recordSwallowingHandlers("Worker.run:42");
        assertTrue(monitor.analyze().hasIssues(), "precondition: the first run reports it");

        monitor.reset();
        assertFalse(monitor.analyze().hasIssues(), "reset clears the findings");
        monitor.recordSwallowingHandlers("Worker.run:42");

        assertTrue(monitor.analyze().ignoredInterrupts.stream().anyMatch(f -> f.contains("Worker.run:42")),
                "the same handler ran again in the next run");
    }

    @Test
    void noEventsReturnNoIssues() {
        InterruptMonitor monitor = new InterruptMonitor();

        InterruptMonitor.InterruptReport report = monitor.analyzeInterruptHandling();

        assertNotNull(report);
        assertFalse(report.hasIssues(), "No events recorded — should report no issues");
        assertTrue(report.ignoredInterrupts.isEmpty());
        assertTrue(report.repeatedIgnoredInterrupts.isEmpty());
        assertTrue(report.blockingWithoutHandling.isEmpty());
    }

    @Test
    void interruptExceptionWithRestoreNoIssue() {
        InterruptMonitor monitor = new InterruptMonitor();

        monitor.recordInterruptException(new InterruptedException("test"));
        monitor.recordInterruptRestored();

        InterruptMonitor.InterruptReport report = monitor.analyzeInterruptHandling();

        assertNotNull(report);
        // The interrupt was restored — ignoredInterrupts should be empty
        assertTrue(report.ignoredInterrupts.isEmpty(),
                "Interrupt that was restored should not appear in ignoredInterrupts");
    }

    @Test
    void interruptExceptionWithoutRestoreDetected() {
        InterruptMonitor monitor = new InterruptMonitor();

        monitor.recordInterruptException(new InterruptedException("swallowed"));
        // deliberately no restore

        InterruptMonitor.InterruptReport report = monitor.analyzeInterruptHandling();

        assertTrue(report.hasIssues(), "Swallowed interrupt must be flagged");
        assertFalse(report.ignoredInterrupts.isEmpty(),
                "ignoredInterrupts should contain the un-restored interrupt");
    }

    @Test
    void ignoredExceptionDetected() {
        InterruptMonitor monitor = new InterruptMonitor();

        monitor.recordIgnoredException("catch block with empty body");

        InterruptMonitor.InterruptReport report = monitor.analyzeInterruptHandling();

        assertTrue(report.hasIssues(), "Explicitly recorded ignored exception must be flagged");
        assertFalse(report.ignoredInterrupts.isEmpty(),
                "ignoredInterrupts must contain the explicitly ignored description");
    }

    @Test
    void blockingWithoutHandlingDetected() {
        InterruptMonitor monitor = new InterruptMonitor();

        monitor.recordBlockingOperationWithoutInterruptHandling("Queue.take()");

        InterruptMonitor.InterruptReport report = monitor.analyzeInterruptHandling();

        assertTrue(report.hasIssues(), "Blocking call without interrupt handling must be flagged");
        assertFalse(report.blockingWithoutHandling.isEmpty(),
                "blockingWithoutHandling must contain the recorded operation");
        assertTrue(report.blockingWithoutHandling.stream().anyMatch(s -> s.contains("Queue.take()")),
                "The operation name should appear in the report");
    }

    @Test
    void nullInterruptedExceptionHandled() {
        InterruptMonitor monitor = new InterruptMonitor();

        // recordInterruptException(null) must not throw
        assertDoesNotThrow(() -> monitor.recordInterruptException(null));

        InterruptMonitor.InterruptReport report = monitor.analyzeInterruptHandling();
        assertNotNull(report);
    }

    @Test
    void disabledDetectorSkipsRecording() {
        InterruptMonitor monitor = new InterruptMonitor();
        monitor.disable();

        monitor.recordInterruptException(new InterruptedException("ignored by disabling"));
        monitor.recordIgnoredException("suppressed");
        monitor.recordBlockingOperationWithoutInterruptHandling("lock.lock()");

        InterruptMonitor.InterruptReport report = monitor.analyzeInterruptHandling();

        assertFalse(report.hasIssues(), "Disabled monitor must not record any events");
    }

    @Test
    void reportToStringContainsIssueInfo() {
        InterruptMonitor monitor = new InterruptMonitor();

        monitor.recordInterruptException(new InterruptedException("not restored"));
        // no restore

        InterruptMonitor.InterruptReport report = monitor.analyzeInterruptHandling();
        String text = report.toString();

        assertNotNull(text);
        assertTrue(text.contains("INTERRUPT HANDLING ISSUES"), "toString() should contain the issue header");
        assertTrue(text.contains("interrupt"), "toString() should describe the interrupt problem");
    }

    @Test
    void analyze_delegatesToAnalyzeInterruptHandling() {
        InterruptMonitor monitor = new InterruptMonitor();
        monitor.recordInterruptException(new InterruptedException("not restored"));

        InterruptMonitor.InterruptReport viaAnalyze = monitor.analyze();
        InterruptMonitor.InterruptReport viaAnalyzeInterruptHandling = monitor.analyzeInterruptHandling();

        assertEquals(viaAnalyzeInterruptHandling.hasIssues(), viaAnalyze.hasIssues());
        assertEquals(viaAnalyzeInterruptHandling.toString(), viaAnalyze.toString());
    }

    // #1612: the same distinction for INTERRUPT_MISHANDLING, the one the default preset runs.
    @Test
    void aSwallowOnALibrarysOwnThreadIsAPrompt() {
        InterruptMonitor monitor = new InterruptMonitor();
        monitor.recordSwallowingHandlers("com.example.Pool.lease:10", true);
        monitor.recordSwallowingHandlers("com.example.Timer.waitForNextTick:20", false);
        monitor.recordSwallowingHandlers("com.example.Timer.start:30", false);
        monitor.recordSwallowingHandlers("com.example.Timer.start:30", true);
        InterruptMonitor.InterruptReport report = monitor.analyze();
        java.util.Map<String, TrustTier> byLocation = new java.util.HashMap<>();
        for (GradedFindings.Grade grade : report.grades()) {
            String location = grade.summary().replaceAll(".* at ([^ ]+) neither .*", "$1");
            byLocation.put(location, grade.tier());
        }
        assertEquals(java.util.Map.of("com.example.Pool.lease:10", TrustTier.FACT,
                "com.example.Timer.waitForNextTick:20", TrustTier.PROMPT,
                "com.example.Timer.start:30", TrustTier.FACT), byLocation, report.toString());
    }

    @Test
    void aSwallowingCatchIsNotReportedAsACaughtInterrupt() {
        InterruptMonitor monitor = new InterruptMonitor();
        monitor.recordSwallowingHandlers("com.example.Poller.poll:42", true);
        monitor.recordSwallowingHandlers("com.example.Pump.run:7", false);

        InterruptMonitor.InterruptReport report = monitor.analyze();
        String text = report.toString();
        assertEquals(2, report.ignoredInterrupts.size(), text);
        assertFalse(text.contains("InterruptedException caught"),
                "the agent read the catch in the bytecode; no interrupt arrived: " + text);
        assertFalse(text.contains("Ignored interrupts:"), "nothing was ignored: " + text);
        assertTrue(text.contains("Catches that would ignore an interrupt:"), text);
        for (String finding : report.ignoredInterrupts) {
            assertTrue(finding.startsWith("The catch of InterruptedException at com.example.P"), finding);
            assertTrue(finding.contains("whether or not an interrupt arrived"), finding);
        }
    }

    @Test
    void anIgnoredInterruptAndASwallowingCatchAreListedApart() {
        InterruptMonitor monitor = new InterruptMonitor();
        monitor.recordInterruptException(new InterruptedException());
        monitor.recordSwallowingHandlers("com.example.Poller.poll:42", true);

        InterruptMonitor.InterruptReport report = monitor.analyze();
        String text = report.toString();
        int ignored = text.indexOf("Ignored interrupts:");
        int caught = text.indexOf("interrupt caught but not restored");
        int catches = text.indexOf("Catches that would ignore an interrupt:");
        int handler = text.indexOf("com.example.Poller.poll:42");
        assertTrue(ignored >= 0 && ignored < caught && caught < catches && catches < handler, text);
        assertEquals(text.indexOf("com.example.Poller.poll:42"), text.lastIndexOf("com.example.Poller.poll:42"),
                "listed once: " + text);
        assertTrue(report.grades().get(0).summary().contains("interrupt caught"),
                "the grades follow the order of the text: " + report.grades());
    }
}
