package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.PooledObjectUseAfterReturnDetector;
import se.deversity.asynctest.example.service.ConnectionPool;

import java.io.IOException;
import java.util.concurrent.CyclicBarrier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test for ConnectionPool.
 *
 * ========================================================================
 * DETECTOR: PooledObjectUseAfterReturnDetector
 *           (DetectorType.POOLED_OBJECT_USE_AFTER_RETURN)
 * ========================================================================
 *
 * A pool lends each connection to one borrower at a time; that is what
 * lets a borrower use it without a lock. Release it twice, once in a
 * catch and once in a finally, and a pool that accepts any release keeps
 * it on its idle stack twice. The next two borrowers both get it, and
 * their requests interleave on one socket. Nothing throws.
 *
 * THE BUG:
 *   - a release on the error path and another in the finally
 *   - a pool that accepts a release of a connection it has not lent
 *
 * THE FIX:
 *   - release exactly once, in the finally
 *   - have the pool ignore a release it has no lease for
 */
class ConnectionPoolTest {

    /** Forwards the pool's lease changes to the detector. */
    private static ConnectionPool.Listener recording(PooledObjectUseAfterReturnDetector d) {
        return new ConnectionPool.Listener() {
            @Override
            public void borrowed(ConnectionPool pool, ConnectionPool.Connection c) {
                d.recordBorrowed(pool, c);
            }

            @Override
            public void returned(ConnectionPool pool, ConnectionPool.Connection c) {
                d.recordReturned(pool, c);
            }
        };
    }

    /** A request that fails, handled the buggy way: released in the catch and in the finally. */
    private static void sendReleasingTwice(ConnectionPool pool) {
        ConnectionPool.Connection c = pool.borrow();
        try {
            throw new IOException("peer reset");
        } catch (IOException e) {
            pool.release(c);
        } finally {
            pool.release(c);
        }
    }

    /** Two threads meet on a barrier and each borrows one connection. */
    private static ConnectionPool.Connection[] twoBorrowers(ConnectionPool pool) throws Exception {
        var barrier = new CyclicBarrier(2);
        var got = new ConnectionPool.Connection[2];
        Thread a = new Thread(() -> { await(barrier); got[0] = pool.borrow(); });
        Thread b = new Thread(() -> { await(barrier); got[1] = pool.borrow(); });
        a.start();
        b.start();
        a.join();
        b.join();
        return got;
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // -----------------------------------------------------------------------
    // Part 1: the bug. The lenient pool keeps the connection twice.
    // -----------------------------------------------------------------------

    @Test
    void releasedTwice_isLentToTwoBorrowers() throws Exception {
        var detector = new PooledObjectUseAfterReturnDetector();
        var pool = ConnectionPool.lenient(recording(detector), 2);
        sendReleasingTwice(pool);
        var got = twoBorrowers(pool);

        assertSame(got[0], got[1], "both borrowers hold the one connection");
        var report = detector.analyze();
        var issues = report.structuredViolations.stream().map(v -> v.attributes().get("issue")).toList();
        assertTrue(issues.contains("doubleReturn") && issues.contains("dualActiveLease"), report::toString);
        assertEquals(IssueSeverity.CRITICAL, report.structuredViolations.get(0).severity());
    }

    // -----------------------------------------------------------------------
    // Part 2: the fix in the pool. The same caller, the same borrowers.
    // -----------------------------------------------------------------------

    @Test
    void strictPool_ignoresTheSecondRelease() throws Exception {
        var detector = new PooledObjectUseAfterReturnDetector();
        var pool = ConnectionPool.strict(recording(detector), 2);
        sendReleasingTwice(pool);
        var got = twoBorrowers(pool);

        assertNotSame(got[0], got[1], "each borrower has its own connection");
        assertFalse(detector.analyze().hasIssues(), () -> detector.analyze().toString());
    }

    // -----------------------------------------------------------------------
    // Part 3: the other half. Reading a connection after giving it back.
    // -----------------------------------------------------------------------

    @Test
    void readAfterRelease_isDetected() {
        var detector = new PooledObjectUseAfterReturnDetector();
        var pool = ConnectionPool.strict(recording(detector), 1);
        var c = pool.borrow();
        pool.release(c);
        detector.recordUse(c, "id");                 // logging the connection after release
        c.id();

        var report = detector.analyze();
        assertTrue(report.structuredViolations.stream()
                .anyMatch(v -> "useAfterReturn".equals(v.attributes().get("issue"))), report::toString);
    }

    // -----------------------------------------------------------------------
    // Part 4: under the runner. Every worker borrows, uses and releases once
    // from a shared strict pool; failOn = HIGH fails the test on a finding,
    // so moving the use after the release turns it red.
    // -----------------------------------------------------------------------

    private static final ConnectionPool SHARED = ConnectionPool.strict(new ConnectionPool.Listener() {
        @Override
        public void borrowed(ConnectionPool pool, ConnectionPool.Connection c) {
            AsyncTestContext.pooledObjectUseAfterReturnDetector().recordBorrowed(pool, c);
        }

        @Override
        public void returned(ConnectionPool pool, ConnectionPool.Connection c) {
            AsyncTestContext.pooledObjectUseAfterReturnDetector().recordReturned(pool, c);
        }
    }, 8);

    @AsyncTest(threads = 4, invocations = 25, includes = DetectorType.POOLED_OBJECT_USE_AFTER_RETURN,
               failOn = FailOn.HIGH)
    void borrowUseReleaseUnderTheRunner() {
        var c = SHARED.borrow();
        try {
            AsyncTestContext.pooledObjectUseAfterReturnDetector().recordUse(c, "id");
            c.id();
        } finally {
            SHARED.release(c);
        }
    }
}
