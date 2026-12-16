package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link PooledObjectUseAfterReturnDetector} (#2163). Each step runs on a named
 * thread joined before the next, so the lease history the detector sees is the one written here.
 * The racing pool with real contention is in {@code DetectorAccuracyEvalTest}.
 */
class PooledObjectUseAfterReturnDetectorTest {

    private final Object pool = new Object();
    private final Object conn = new Object();

    private static void on(String name, Runnable step) throws InterruptedException {
        AtomicReference<Throwable> died = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                step.run();
            } catch (Throwable e) {
                died.set(e);
            }
        }, name);
        t.start();
        t.join();
        if (died.get() != null) {
            throw new AssertionError("step on " + name + " failed", died.get());
        }
    }

    private static List<String> issues(PooledObjectUseAfterReturnDetector.Report report) {
        return report.structuredViolations.stream()
                .map(v -> String.valueOf(v.attributes().get("issue")))
                .toList();
    }

    @Test
    @DisplayName("nothing recorded is clean")
    void cleanWhenNothingRecorded() {
        var report = new PooledObjectUseAfterReturnDetector().analyze();
        assertFalse(report.hasIssues());
        assertTrue(report.toString().contains("clean"));
    }

    @Test
    @DisplayName("borrow, use, return, then another thread's borrow and use is clean")
    void cleanLeasesInTurn() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        on("t1", () -> {
            d.recordBorrowed(pool, conn);
            d.recordUse(conn, "query");
            d.recordReturned(pool, conn);
        });
        on("t2", () -> {
            d.recordBorrowed(pool, conn);
            d.recordUse(conn, "query");
            d.recordReturned(pool, conn);
        });
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    @DisplayName("a thread using the object after returning it fires")
    void useAfterReturnFires() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        on("t1", () -> {
            d.recordBorrowed(pool, conn);
            d.recordReturned(pool, conn);
            d.recordUse(conn, "describe");
        });
        var report = d.analyze();
        assertEquals(List.of("useAfterReturn"), issues(report), report::toString);
        Violation v = report.structuredViolations.get(0);
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertEquals("describe", v.attributes().get("operation"));
        assertTrue(v.message().contains("'t1'"), v::message);
    }

    @Test
    @DisplayName("the previous holder using the object while another thread holds the lease fires")
    void useDuringAnotherLeaseFires() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        // t1 must be one thread across its two steps: the returner is known by identity.
        var t1 = java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "t1"));
        try {
            t1.submit(() -> {
                d.recordBorrowed(pool, conn);
                d.recordReturned(pool, conn);
            }).get();
            on("t2", () -> d.recordBorrowed(pool, conn));
            t1.submit(() -> d.recordUse(conn, "query")).get();
        } catch (java.util.concurrent.ExecutionException e) {
            throw new AssertionError(e);
        } finally {
            t1.shutdownNow();
        }
        var report = d.analyze();
        assertEquals(List.of("useAfterReturn"), issues(report), report::toString);
        assertTrue(report.structuredViolations.get(0).message().contains("'t2'"),
                () -> report.structuredViolations.get(0).message());
    }

    @Test
    @DisplayName("a holder handing the object to a helper thread inside its lease is clean")
    void handOffInsideALeaseIsClean() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        on("owner", () -> d.recordBorrowed(pool, conn));
        on("helper", () -> d.recordUse(conn, "write"));
        on("helper", () -> d.recordReturned(pool, conn));
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    @DisplayName("returning an object that is already back in the pool fires")
    void doubleReturnFires() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        on("t1", () -> {
            d.recordBorrowed(pool, conn);
            d.recordReturned(pool, conn);
        });
        on("t2", () -> d.recordReturned(pool, conn));
        var report = d.analyze();
        assertEquals(List.of("doubleReturn"), issues(report), report::toString);
        assertEquals(IssueSeverity.CRITICAL, report.structuredViolations.get(0).severity());
    }

    @Test
    @DisplayName("a borrow of an object another thread still holds fires")
    void dualActiveLeaseFires() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        on("t1", () -> d.recordBorrowed(pool, conn));
        on("t2", () -> d.recordBorrowed(pool, conn));
        var report = d.analyze();
        assertEquals(List.of("dualActiveLease"), issues(report), report::toString);
        Violation v = report.structuredViolations.get(0);
        assertEquals(IssueSeverity.CRITICAL, v.severity());
        assertTrue(v.message().contains("'t1'") && v.message().contains("'t2'"), v::message);
    }

    @Test
    @DisplayName("a first return with no recorded borrow, as a pool's prefill, is clean")
    void prefillReturnIsClean() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        on("init", () -> d.recordReturned(pool, conn));
        on("t1", () -> {
            d.recordBorrowed(pool, conn);
            d.recordUse(conn, "query");
        });
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    @DisplayName("a use of an object the detector never saw lent is ignored")
    void untrackedUseIsIgnored() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        on("t1", () -> d.recordUse(conn, "query"));
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    @DisplayName("counts accumulate per object and kind, and analyze is idempotent")
    void countsAccumulate() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        on("t1", () -> {
            d.recordBorrowed(pool, conn);
            d.recordReturned(pool, conn);
            d.recordUse(conn, "a");
            d.recordUse(conn, "b");
        });
        var first = d.analyze();
        assertEquals(2, first.structuredViolations.get(0).attributes().get("count"));
        assertEquals("b", first.structuredViolations.get(0).attributes().get("operation"));
        assertEquals(first.violations, d.analyze().violations);
    }

    @Test
    @DisplayName("null arguments record nothing, and reset forgets every object")
    void nullsAndReset() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        on("t1", () -> {
            d.recordBorrowed(pool, null);
            d.recordReturned(pool, null);
            d.recordUse(null, "x");
            d.recordBorrowed(null, conn);
            d.recordBorrowed(null, conn);
        });
        assertEquals(List.of("dualActiveLease"), issues(d.analyze()), "a pool may be unnamed");
        d.reset();
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    @DisplayName("a woven return counts only while the object is lent, as the pool refuses another (#2183)")
    void aWovenReturnCountsOnlyWhileLent() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        on("t1", () -> {
            d.recordPoolReturned(pool, conn); // never lent: nothing
            d.recordBorrowed(pool, conn);
            d.recordPoolReturned(pool, conn);
            d.recordPoolReturned(pool, conn); // refused by the pool: nothing
        });
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
        on("t1", () -> d.recordFieldUse(conn, "Conn.rows"));
        assertEquals(List.of("useAfterReturn"), issues(d.analyze()), "the return still ended the lease");
    }

    @Test
    @DisplayName("a woven take of a lease the thread already holds is the pool's nested call, not a second lease (#2183)")
    void aNestedWovenBorrowIsTheSameLease() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        on("t1", () -> {
            d.recordPoolBorrowed(pool, conn); // borrowObject(Duration), inside the pool
            d.recordPoolBorrowed(pool, conn); // borrowObject(), at the caller
        });
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
        on("t2", () -> d.recordPoolBorrowed(pool, conn));
        assertEquals(List.of("dualActiveLease"), issues(d.analyze()), "another thread's take is still a second lease");
    }

    @Test
    @DisplayName("a woven field use after return fires and is graded OBSERVED; a recorded one ASSERTED (#2183)")
    void aFieldUseAfterReturnIsObserved() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        Object recorded = new Object();
        on("t1", () -> {
            d.recordBorrowed(pool, conn);
            d.recordFieldUse(conn, "Conn.rows"); // the holder's own use
            d.recordPoolReturned(pool, conn);
            d.recordFieldUse(conn, "Conn.rows");
            d.recordBorrowed(pool, recorded);
            d.recordReturned(pool, recorded);
            d.recordUse(recorded, "query");
        });
        var report = d.analyze();
        assertEquals(List.of("useAfterReturn", "useAfterReturn"), issues(report));
        assertEquals(java.util.Set.of(DetectorTrust.Evidence.OBSERVED, DetectorTrust.Evidence.ASSERTED),
                report.grades().stream().map(GradedFindings.Grade::evidence)
                        .collect(java.util.stream.Collectors.toSet()));
        assertTrue(report.grades().stream().allMatch(g -> g.tier() == TrustTier.FACT
                && g.severity() == IssueSeverity.HIGH));
    }

    @Test
    @DisplayName("a field use inside the pool's own call is the pool's, not the caller's (#2141, #2183)")
    void aFieldUseInsideThePoolsCallIsExcused() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        on("t1", () -> {
            d.recordBorrowed(pool, conn);
            d.recordPoolReturned(pool, conn);
            com.example.fakepool.pool2.impl.GenericObjectPool.returnObject(
                    () -> d.recordFieldUse(conn, "Conn.rows"));
        });
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    @DisplayName("a pooled object is not kept alive by the detector")
    void pooledObjectIsNotRetained() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        AbstractInstanceDetectorTest.assertNotRetained(o -> {
            d.recordBorrowed(pool, o);
            d.recordReturned(pool, o);
        });
    }
}
