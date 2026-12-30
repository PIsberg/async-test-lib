package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.LockSupportMisuseDetector;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test for Gate.
 *
 * ========================================================================
 * DETECTOR: LockSupportMisuseDetector (DetectorType.LOCK_SUPPORT_MISUSE)
 * ========================================================================
 *
 * LockSupport.park releases no lock and does not clear an interrupt.
 *
 * THE BUGS:
 *   - Gate.awaitInsideTheLock: the opener needs the lock the visitor parks with
 *   - Gate.awaitDeafly: an interrupted visitor spins
 *
 * THE FIX:
 *   - Gate.await: no lock held, and the interrupt cleared and set again at the end
 */
class GateTest {

    /** Parks as the gate asks, with the gate's own lock named to the detector. */
    private static Gate.Parking watched(LockSupportMisuseDetector detector) {
        return (gate, nanos) -> {
            detector.recordPark(gate);
            LockSupport.parkNanos(gate, nanos);
            detector.recordParkReturned();
        };
    }

    private static Thread opening(Gate gate) {
        Thread opener = new Thread(gate::open, "opener");
        opener.start();
        return opener;
    }

    // -----------------------------------------------------------------------
    // Part 1: what each bug does.
    // -----------------------------------------------------------------------

    @Test
    void aVisitorInsideTheLockKeepsTheOpenerOut() throws InterruptedException {
        Thread[] opener = new Thread[1];
        Gate[] gate = new Gate[1];
        gate[0] = new Gate((blocker, nanos) -> {
            if (opener[0] == null) {
                opener[0] = opening(gate[0]);
            }
            LockSupport.parkNanos(blocker, nanos);
        });

        assertFalse(gate[0].awaitInsideTheLock(200), "open() was called, and waited for the lock");
        opener[0].join();
        assertTrue(gate[0].await(10_000), "it is open now");
    }

    @Test
    void aDeafVisitorSpins() {
        AtomicInteger parks = new AtomicInteger();
        Gate gate = new Gate((blocker, nanos) -> {
            parks.incrementAndGet();
            LockSupport.parkNanos(blocker, nanos);
        });

        Thread.currentThread().interrupt();
        gate.awaitDeafly(50);
        assertTrue(parks.getAndSet(0) > 100, "every park returned at once");

        gate.await(50);
        assertTrue(parks.get() < 100, "the first one did, and the next one waited");
        assertTrue(Thread.interrupted(), "the caller still learns of the interrupt");
    }

    // -----------------------------------------------------------------------
    // Part 2: the detector sees both.
    // -----------------------------------------------------------------------

    @Test
    void awaitInsideTheLock_isReported() {
        var detector = new LockSupportMisuseDetector();
        new Gate(watched(detector)).awaitInsideTheLock(5);

        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("parkUnderLock", v.attributes().get("issue"));
        assertEquals("the monitor of a Gate", v.attributes().get("lock"));
        assertEquals(IssueSeverity.MEDIUM, v.severity());
    }

    @Test
    void awaitDeafly_isReported() {
        var detector = new LockSupportMisuseDetector();
        Gate.Parking parking = watched(detector);
        AtomicInteger parks = new AtomicInteger();
        Gate[] gate = new Gate[1];
        gate[0] = new Gate((blocker, nanos) -> {
            parking.parkNanos(blocker, nanos);
            if (parks.incrementAndGet() == 5) {
                gate[0].open(); // so the visit ends after five parks, however slow the machine is
            }
        });

        Thread.currentThread().interrupt();
        assertTrue(gate[0].awaitDeafly(60_000));
        assertTrue(Thread.interrupted());

        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("interruptedSpin", v.attributes().get("issue"));
        assertEquals(IssueSeverity.HIGH, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 3: under the runner. failOn = MEDIUM turns awaitInsideTheLock red.
    // -----------------------------------------------------------------------

    private static boolean visit(Gate gate) {
        return gate.await(200);
    }

    @AsyncTest(threads = 4, invocations = 5, includes = {DetectorType.LOCK_SUPPORT_MISUSE},
               failOn = FailOn.MEDIUM)
    void visitorsUnderTheRunner() throws InterruptedException {
        Gate gate = new Gate(watched(AsyncTestContext.lockSupportMisuseDetector()));
        Thread opener = opening(gate);
        visit(gate);
        opener.join();
    }
}
