package se.deversity.asynctest.diagnostics;

import com.example.fakepool.pool2.impl.GenericObjectPool;
import com.example.fakepool.pool2.impl.Pooled;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
    private final java.util.concurrent.ExecutorService helper = java.util.concurrent.Executors.newSingleThreadExecutor();
    /** A pool the library trusts, with the object back in it until a test says otherwise. */
    private final GenericObjectPool real = new GenericObjectPool();

    @BeforeEach
    void theObjectIsIdle() {
        real.put(conn, Pooled.State.IDLE);
    }

    @AfterEach
    void stopTheHelper() {
        helper.shutdownNow();
    }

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
            d.recordPoolReturned(real, conn); // never lent: nothing
            d.recordPoolBorrowed(real, conn);
            d.recordPoolReturned(real, conn);
            d.recordPoolReturned(real, conn); // refused by the pool: nothing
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
        assertFalse(d.analyze().hasIssues(), "the pool lends one object once, so t1's return was not seen (#2207 review)");
        on("t2", () -> d.recordBorrowed(pool, conn));
        assertEquals(List.of("dualActiveLease"), issues(d.analyze()), "a borrow the test records is taken at its word");
    }

    @Test
    @DisplayName("a woven field use after return fires and is graded OBSERVED; a recorded one ASSERTED (#2183)")
    void aFieldUseAfterReturnIsObserved() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        Object recorded = new Object();
        on("t1", () -> {
            d.recordPoolBorrowed(real, conn);
            d.recordFieldUse(conn, "Conn.rows"); // the holder's own use
            d.recordPoolReturned(real, conn);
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
            d.recordPoolBorrowed(real, conn);
            d.recordPoolReturned(real, conn);
            com.example.fakepool.pool2.impl.GenericObjectPool.returnObject(
                    () -> d.recordFieldUse(conn, "Conn.rows"));
        });
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    @DisplayName("a pool that cannot be asked is named only for a use that would be reported (#2211 review)")
    void anUnreadablePoolIsNamedForACallersUseOnly() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        var unreadable = new com.example.pool2fixture.shaded.org.apache.commons.pool2.impl.GenericObjectPool();
        on("t1", () -> {
            d.recordPoolBorrowed(unreadable, conn);
            d.recordPoolReturned(unreadable, conn);
            com.example.fakepool.pool2.impl.GenericObjectPool.returnObject(
                    () -> d.recordFieldUse(conn, "Conn.rows"));
        });
        assertEquals(null, d.unreadablePool(), "a factory's passivateObject is the pool's own use");
        on("t1", () -> d.recordFieldUse(conn, "Conn.rows"));
        assertEquals(unreadable.getClass().getName(), d.unreadablePool(), "the caller's use could not be judged");
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    @DisplayName("a use under a borrow the agent did not see is the new holder's (#2207 review)")
    void aUseUnderAnUnseenBorrowIsSilent() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        on("t1", () -> {
            d.recordPoolBorrowed(real, conn);
            d.recordPoolReturned(real, conn);
            real.put(conn, Pooled.State.ALLOCATED); // borrowed again through pool::borrowObject
            d.recordMethodUse(conn, "Conn.query");
            d.recordFieldUse(conn, "Conn.rows");
        });
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
        real.put(conn, Pooled.State.IDLE);
        on("t1", () -> d.recordMethodUse(conn, "Conn.query"));
        assertEquals(List.of("useAfterReturn"), issues(d.analyze()), "once the pool has it back, it fires");
    }

    @Test
    @DisplayName("a use by the last returner under another thread's lease is silent: it may have been handed over (#2207 review)")
    void aLeaseHandedToThePreviousReturnerAndReturnedByItsBorrowerIsSilent() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        onHelper(() -> {
            d.recordPoolBorrowed(real, conn);
            d.recordPoolReturned(real, conn);
        });
        on("t2", () -> {
            d.recordPoolBorrowed(real, conn);
            onHelper(() -> d.recordMethodUse(conn, "Conn.query")); // t2 waits for it, then returns
            d.recordPoolReturned(real, conn);
        });
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
        onHelper(() -> d.recordMethodUse(conn, "Conn.query"));
        assertEquals(List.of("useAfterReturn"), issues(d.analyze()), "once nobody holds it, it fires");
    }

    @Test
    @DisplayName("a lease handed to the thread that returned the previous one is silent (#2207 review)")
    void aLeaseHandedOverIsSilent() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        for (int round = 0; round < 3; round++) {
            on("worker", () -> d.recordPoolBorrowed(real, conn));
            onHelper(() -> {
                d.recordMethodUse(conn, "Conn.query");
                d.recordPoolReturned(real, conn);
            });
        }
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    /** A pooled object whose methods each tell the detector of their entry, as woven ones do. */
    private static final class Session implements java.util.function.Supplier<String> {
        private final PooledObjectUseAfterReturnDetector d;

        Session(PooledObjectUseAfterReturnDetector d) {
            this.d = d;
        }

        void query() {
            d.recordMethodUse(this, "Session.query");
            execute();
        }

        void query(int rows) {
            d.recordMethodUse(this, "Session.query");
            query();
        }

        @Override
        public String get() { // a call through Supplier reaches it by a bridge
            d.recordMethodUse(this, "Session.get");
            return "";
        }

        void execute() {
            d.recordMethodUse(this, "Session.execute");
        }

        void close() {
            execute();
        }
    }

    @Test
    @DisplayName("a call is one use, named after what the caller called, and close() calling on is none (#2207 review)")
    void anInnerCallIsNotAnotherUse() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        var closed = new Session(d);
        var queried = new Session(d);
        real.put(closed, Pooled.State.IDLE);
        real.put(queried, Pooled.State.IDLE);
        on("t1", () -> {
            d.recordPoolBorrowed(real, closed);
            d.recordPoolReturned(real, closed);
            closed.close();
        });
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
        on("t1", () -> {
            d.recordPoolBorrowed(real, queried);
            d.recordPoolReturned(real, queried);
            queried.query(10);
        });
        var report = d.analyze();
        assertEquals(List.of("useAfterReturn"), issues(report));
        assertEquals(1, report.structuredViolations.get(0).attributes().get("count"));
        assertEquals("Session.query", report.structuredViolations.get(0).attributes().get("operation"));
    }

    @Test
    @DisplayName("a call through a generic interface, which a bridge method makes, is one use")
    void aCallThroughABridgeIsAUse() throws InterruptedException {
        var d = new PooledObjectUseAfterReturnDetector();
        var session = new Session(d);
        real.put(session, Pooled.State.IDLE);
        on("t1", () -> {
            d.recordPoolBorrowed(real, session);
            d.recordPoolReturned(real, session);
            java.util.function.Supplier<?> through = session;
            through.get();
        });
        var report = d.analyze();
        assertEquals(List.of("useAfterReturn"), issues(report), report::toString);
        assertEquals(1, report.structuredViolations.get(0).attributes().get("count"));
    }

    /** Runs {@code step} on one thread kept across calls, as an executor's is. */
    private void onHelper(Runnable step) {
        try {
            helper.submit(step).get(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("step on the helper failed", e);
        }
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
