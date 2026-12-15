package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.lang.ref.WeakReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The detector reads {@code Job.isActive()} reflectively and has no kotlinx dependency, so
 * {@link FakeJob} stands in for a kotlinx Job: public, with a public isActive().
 */
class UnstructuredCoroutineLeakDetectorTest {

    /** Public, with a public isActive(), like kotlinx's JobSupport. */
    public static class FakeJob {
        volatile boolean active = true;

        public boolean isActive() {
            return active;
        }

        /** Completes after {@code millis}, on a thread of its own. */
        FakeJob completeAfter(long millis) {
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep(millis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                active = false;
            });
            t.setDaemon(true);
            t.start();
            return this;
        }

        @Override
        public String toString() {
            return "FakeJob{" + (active ? "Active" : "Completed") + "}";
        }
    }

    /** No isActive(): not a Job the detector can read. */
    static final class NotAJob {
    }

    private static Violation only(UnstructuredCoroutineLeakDetector d) {
        var report = d.analyze();
        assertEquals(1, report.structuredViolations.size(), report::toString);
        return report.structuredViolations.get(0);
    }

    @Test
    @DisplayName("a launched coroutine still active when the run ends is HIGH")
    void activeAfterTheRunFires() {
        var d = new UnstructuredCoroutineLeakDetector();
        FakeJob job = new FakeJob();

        d.recordLaunched(job, "GlobalScope.launch in refreshInBackground");

        Violation v = only(d);
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertEquals("coroutineOutlivedRun", v.attributes().get("issue"));
        assertEquals("GlobalScope.launch in refreshInBackground", v.attributes().get("site"));
        assertEquals(1, v.attributes().get("count"));
        assertTrue(String.valueOf(v.attributes().get("example")).contains("FakeJob{Active}"), v.message());
        job.active = false;
    }

    @Test
    @DisplayName("a completed or cancelled coroutine is silent")
    void completedIsSilent() {
        var d = new UnstructuredCoroutineLeakDetector();
        FakeJob job = new FakeJob();
        d.recordLaunched(job, "launch");
        job.active = false;

        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);
    }

    @Test
    @DisplayName("a coroutine that finishes inside the teardown grace is silent")
    void finishingWithinTheGraceIsSilent() {
        var d = new UnstructuredCoroutineLeakDetector();
        d.recordLaunched(new FakeJob().completeAfter(30), "launch");

        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);
    }

    @Test
    @DisplayName("a coroutine that runs on past the grace still fires")
    void outlivingTheGraceFires() {
        var d = new UnstructuredCoroutineLeakDetector();
        FakeJob job = new FakeJob().completeAfter(2_000);
        d.recordLaunched(job, "launch");

        assertTrue(d.analyze().hasIssues());
        job.active = false;
    }

    @Test
    @DisplayName("leaked coroutines are grouped by launch site")
    void groupedBySite() {
        var d = new UnstructuredCoroutineLeakDetector();
        FakeJob a = new FakeJob();
        FakeJob b = new FakeJob();
        FakeJob c = new FakeJob();
        d.recordLaunched(a, "poller");
        d.recordLaunched(b, "poller");
        d.recordLaunched(c, "audit");

        var report = d.analyze();
        assertEquals(2, report.structuredViolations.size(), report::toString);
        assertTrue(report.structuredViolations.stream()
                .anyMatch(v -> "poller".equals(v.attributes().get("site")) && Integer.valueOf(2).equals(v.attributes().get("count"))));
        a.active = false;
        b.active = false;
        c.active = false;
    }

    @Test
    @DisplayName("an object with no isActive(), a null job or a null site are tolerated")
    void unreadableAndNulls() {
        var d = new UnstructuredCoroutineLeakDetector();
        d.recordLaunched(new NotAJob(), "launch");
        d.recordLaunched(null, "launch");
        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);

        FakeJob job = new FakeJob();
        d.recordLaunched(job, null);
        assertEquals("launch", only(d).attributes().get("site"));
        job.active = false;
    }

    @Test
    @DisplayName("recording the same job twice counts it once")
    void sameJobOnce() {
        var d = new UnstructuredCoroutineLeakDetector();
        FakeJob job = new FakeJob();
        d.recordLaunched(job, "launch");
        d.recordLaunched(job, "launch");

        assertEquals(1, only(d).attributes().get("count"));
        job.active = false;
    }

    @Test
    @DisplayName("reset forgets every launch")
    void resetClears() {
        var d = new UnstructuredCoroutineLeakDetector();
        FakeJob job = new FakeJob();
        d.recordLaunched(job, "launch");

        d.reset();

        assertFalse(d.analyze().hasIssues());
        assertTrue(d.analyze().toString().contains("clean"));
        job.active = false;
    }

    @Test
    @DisplayName("a job is not kept alive by the detector")
    void jobIsWeaklyHeld() throws InterruptedException {
        var d = new UnstructuredCoroutineLeakDetector();
        FakeJob job = new FakeJob();
        d.recordLaunched(job, "launch");
        WeakReference<Object> ref = new WeakReference<>(job);
        job = null;
        IdentityKey.forgetLookup();

        for (int i = 0; i < 50 && ref.get() != null; i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertNull(ref.get(), "the detector kept the job reachable");
        assertFalse(d.analyze().hasIssues(), "a collected job is not reported");
    }

    @Test
    @DisplayName("while holding, analyze reports nothing and the teardown judgement reports what is still active (#2193)")
    void heldUntilTeardown() {
        var d = new UnstructuredCoroutineLeakDetector();
        FakeJob cancelledInTeardown = new FakeJob();
        FakeJob leaked = new FakeJob();
        d.recordLaunched(cancelledInTeardown, "scoped");
        d.recordLaunched(leaked, "global");
        d.holdActiveUntilTeardown();

        assertFalse(d.analyze().hasIssues(), "inside the test method both are still active, and held");

        cancelledInTeardown.active = false; // what @AfterEach does to a class-scoped scope
        var after = d.analyzeAfterTeardown();
        assertEquals(1, after.structuredViolations.size(), after::toString);
        assertEquals("global", after.structuredViolations.get(0).attributes().get("site"));
        assertTrue(after.structuredViolations.get(0).message().contains("the test's teardown"), after::toString);

        leaked.active = false; // what an enclosing @AfterAll does
        assertFalse(d.analyzeAfterTeardown().hasIssues(), "judged again after @AfterAll, nothing is left");
    }
}
