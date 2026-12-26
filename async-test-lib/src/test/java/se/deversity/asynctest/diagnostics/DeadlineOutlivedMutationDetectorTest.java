package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeadlineOutlivedMutationDetectorTest {

    private static Map<String, Object> only(DeadlineOutlivedMutationDetector d) {
        var report = d.analyze();
        assertEquals(1, report.structuredViolations.size(), report::toString);
        return report.structuredViolations.get(0).attributes();
    }

    @Test
    void cleanWhenNothingRecorded() {
        var d = new DeadlineOutlivedMutationDetector();
        assertFalse(d.analyze().hasIssues());
        assertTrue(d.analyze().toString().contains("clean"));
    }

    @Test
    void aWriteAfterAnExplicitExpiryFires() {
        var d = new DeadlineOutlivedMutationDetector();
        Object attempt = new Object();
        d.recordDeadlineExpired(attempt);
        d.recordMutation(attempt, "orders");
        var report = d.analyze();
        assertEquals(IssueSeverity.HIGH, report.structuredViolations.get(0).severity());
        Map<String, Object> a = only(d);
        assertEquals("mutationAfterDeadline", a.get("issue"));
        assertEquals("orders", a.get("target"));
        assertEquals(1, a.get("count"));
    }

    @Test
    void aWriteBeforeTheExpiryIsSilent() {
        var d = new DeadlineOutlivedMutationDetector();
        Object attempt = new Object();
        d.recordMutation(attempt, "orders");
        d.recordDeadlineExpired(attempt);
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void anotherTasksExpiryDoesNotCount() {
        var d = new DeadlineOutlivedMutationDetector();
        d.recordDeadlineExpired(new Object());
        d.recordMutation(new Object(), "orders");
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void orTimeoutIsReadFromTheWatchedFuture() throws Exception {
        var d = new DeadlineOutlivedMutationDetector();
        Object attempt = new Object();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var wrote = new CountDownLatch(1);
        CompletableFuture<String> work = CompletableFuture.supplyAsync(() -> {
            started.countDown();
            await(release);
            d.recordMutation(attempt, "ledger");
            wrote.countDown();
            return "late";
        });
        // The deadline goes on once the attempt runs: a future that times out before its task starts
        // never runs the task.
        assertTrue(started.await(10, TimeUnit.SECONDS), "the attempt never started");
        CompletableFuture<String> bounded = d.watch(work.orTimeout(10, TimeUnit.MILLISECONDS), attempt);
        var thrown = assertThrows(CompletionException.class, bounded::join);
        assertTrue(thrown.getCause() instanceof TimeoutException);
        release.countDown();
        assertTrue(wrote.await(10, TimeUnit.SECONDS));
        assertEquals("ledger", only(d).get("target"));
    }

    @Test
    void aWatchedFutureThatCompletesInTimeIsSilent() {
        var d = new DeadlineOutlivedMutationDetector();
        Object attempt = new Object();
        var bounded = d.watch(CompletableFuture.completedFuture("done").orTimeout(10, TimeUnit.SECONDS), attempt);
        assertEquals("done", bounded.join());
        d.recordMutation(attempt, "ledger");
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void aWatchedFutureThatFailsOtherwiseIsSilent() {
        var d = new DeadlineOutlivedMutationDetector();
        Object attempt = new Object();
        d.watch(CompletableFuture.failedFuture(new IllegalStateException("boom")), attempt);
        d.recordMutation(attempt, "ledger");
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void watchReturnsTheSameFutureAndToleratesNulls() {
        var d = new DeadlineOutlivedMutationDetector();
        CompletableFuture<String> f = new CompletableFuture<>();
        assertSame(f, d.watch(f, null));
        assertEquals(null, d.watch(null, new Object()));
        d.recordDeadlineExpired(null);
        d.recordMutation(null, "x");
        Object attempt = new Object();
        d.recordDeadlineExpired(attempt);
        d.recordMutation(attempt, null);
        assertEquals("shared state", only(d).get("target"));
    }

    @Test
    void writesAreGroupedByTargetAcrossAttempts() {
        var d = new DeadlineOutlivedMutationDetector();
        for (int i = 0; i < 3; i++) {
            Object attempt = new Object();
            d.recordDeadlineExpired(attempt);
            d.recordMutation(attempt, "orders");
            d.recordMutation(attempt, "orders");
        }
        Map<String, Object> a = only(d);
        assertEquals(6, a.get("count"));
        assertEquals(3, a.get("attempts"));
        assertEquals(d.analyze().violations, d.analyze().violations);
    }

    @Test
    void resetClears() {
        var d = new DeadlineOutlivedMutationDetector();
        Object attempt = new Object();
        d.recordDeadlineExpired(attempt);
        d.reset();
        d.recordMutation(attempt, "orders");
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void anAttemptIsNotRetained() throws InterruptedException {
        var d = new DeadlineOutlivedMutationDetector();
        AbstractInstanceDetectorTest.assertNotRetained(o -> {
            d.watch(new CompletableFuture<>(), o);
            d.recordDeadlineExpired(o);
            d.recordMutation(o, "orders");
        });
        assertTrue(d.analyze().hasIssues(), "the finding outlives the attempt it names");
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
