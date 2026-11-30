package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SpuriousWakeupDetectorTest {

    @Test
    void cleanWhenWaitInsideLoop() {
        var d = new SpuriousWakeupDetector();
        var lock = new Object();
        d.recordWait(lock, "my-lock", true, Thread.currentThread());
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void hazardWhenWaitOutsideLoop() {
        var d = new SpuriousWakeupDetector();
        var lock = new Object();
        d.recordWait(lock, "my-lock", false, Thread.currentThread());

        var report = d.analyze();
        assertTrue(report.hasIssues());
        String msg = report.violations.get(0);
        assertTrue(msg.contains("my-lock"));
        assertTrue(msg.contains("outside a condition-checking loop"));
        assertEquals(1, report.structuredViolations.size());
        assertEquals("SpuriousWakeup", report.structuredViolations.get(0).detector());
        assertEquals(IssueSeverity.HIGH, report.structuredViolations.get(0).severity());
    }

    @Test
    void nullMonitorAndThreadAreIgnored() {
        var d = new SpuriousWakeupDetector();
        var lock = new Object();
        d.recordWait(null, "my-lock", false, Thread.currentThread());
        d.recordWait(lock, "my-lock", false, null);
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void missingMonitorNameFallsBackToIdentity() {
        var d = new SpuriousWakeupDetector();
        var lock = new Object();
        d.recordWait(lock, null, false, Thread.currentThread());

        var report = d.analyze();
        assertTrue(report.hasIssues());
        assertTrue(report.violations.get(0).contains("Monitor@"));
    }

    @Test
    void reportToStringReflectsState() {
        var clean = new SpuriousWakeupDetector().analyze();
        assertEquals("SPURIOUS WAKEUP HAZARD — clean", clean.toString());

        var d = new SpuriousWakeupDetector();
        var lock = new Object();
        d.recordWait(lock, "my-lock", false, Thread.currentThread());
        String rendered = d.analyze().toString();
        assertTrue(rendered.contains("SPURIOUS WAKEUP HAZARD DETECTED"));
        assertTrue(rendered.contains("my-lock"));
    }

    /** The detector releases a subject the code under test dropped (#918). */
    @Test
    void doesNotKeepARecordedSubjectAlive() throws InterruptedException {
        SpuriousWakeupDetector d = new SpuriousWakeupDetector();
        AbstractInstanceDetectorTest.assertNotRetained(Object::new, m -> d.recordWait(m, null, false, Thread.currentThread()));
    }

    @Test
    void theMessageNamesAFewThreadsAndCountsTheRest() throws InterruptedException {
        // 1,500 virtual workers made a 35,000-character line in the probe hunt (#1605).
        SpuriousWakeupDetector detector = new SpuriousWakeupDetector();
        Object monitor = new Object();
        for (int i = 0; i < 12; i++) {
            Thread t = new Thread(() -> detector.recordWait(monitor, "Monitor@1", false, Thread.currentThread()),
                    "waiter-" + i);
            t.start();
            t.join();
        }
        SpuriousWakeupDetector.Report report = detector.analyze();
        String msg = report.violations.get(0);
        assertTrue(msg.contains("and 7 more"), msg);
        assertEquals(5, msg.split("waiter-", -1).length - 1, "five threads named: " + msg);
        assertEquals(12, ((java.util.List<?>) report.structuredViolations.get(0).attributes().get("threadsOutsideLoop")).size(),
                "the structured finding keeps every thread");
    }
}
