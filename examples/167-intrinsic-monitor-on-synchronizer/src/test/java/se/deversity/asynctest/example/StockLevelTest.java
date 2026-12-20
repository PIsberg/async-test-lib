package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.IntrinsicMonitorOnSynchronizerDetector;
import se.deversity.asynctest.diagnostics.IssueSeverity;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test for StockLevel.
 *
 * ========================================================================
 * DETECTOR: IntrinsicMonitorOnSynchronizerDetector
 *           (DetectorType.INTRINSIC_MONITOR_ON_SYNCHRONIZER)
 * ========================================================================
 *
 * Every object has a monitor, a ReentrantLock too. synchronized (lock) takes
 * that monitor and leaves the lock free.
 *
 * THE BUG:
 *   - StockLevel.restockOnTheMonitor: synchronized (lock)
 *
 * THE FIX:
 *   - StockLevel.restock: lock.lock(), as reserve does
 */
class StockLevelTest {

    private static StockLevel.Probe recording(IntrinsicMonitorOnSynchronizerDetector d) {
        return new StockLevel.Probe() {
            @Override
            public void onMonitor(Object monitor) {
                d.recordMonitorEnter(monitor, "StockLevel.lock");
            }

            @Override
            public void locked(Object lock) {
                d.recordApiUse(lock, "StockLevel.lock");
            }
        };
    }

    // -----------------------------------------------------------------------
    // Part 1: one thread at a time, the buggy class is correct.
    // -----------------------------------------------------------------------

    @Test
    void restockOnTheMonitor_passesSequentially() {
        var stock = new StockLevel(10, StockLevel.Probe.NONE);
        stock.reserve(3);
        stock.restockOnTheMonitor(5);

        assertEquals(12, stock.units());
    }

    // -----------------------------------------------------------------------
    // Part 2: the bug. While one thread is inside restockOnTheMonitor, another
    // completes a whole reserve().
    // -----------------------------------------------------------------------

    @Test
    void restockOnTheMonitor_excludesNobody() {
        var detector = new IntrinsicMonitorOnSynchronizerDetector();
        var recorder = recording(detector);
        var reservedInside = new AtomicBoolean();
        var stock = new StockLevel[1];
        stock[0] = new StockLevel(10, new StockLevel.Probe() {
            @Override
            public void onMonitor(Object monitor) {
                recorder.onMonitor(monitor);
                Thread other = new Thread(() -> stock[0].reserve(1));
                other.start();
                try {
                    other.join(10_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                reservedInside.set(!other.isAlive());
            }

            @Override
            public void locked(Object lock) {
                recorder.locked(lock);
            }
        });
        stock[0].restockOnTheMonitor(1);

        assertTrue(reservedInside.get(), "reserve() ran to its end inside the synchronized block");
        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("bypassedLock", v.attributes().get("issue"));
        assertEquals(IssueSeverity.HIGH, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 3: under the runner. failOn = HIGH fails the test on a finding, so
    // switching put() to restockOnTheMonitor turns it red.
    // -----------------------------------------------------------------------

    private static void put(StockLevel stock) {
        stock.restock(1);
    }

    @AsyncTest(threads = 4, invocations = 20, timeoutMs = 30_000,
               includes = {DetectorType.INTRINSIC_MONITOR_ON_SYNCHRONIZER}, failOn = FailOn.HIGH)
    void restock_usesTheLock() {
        var detector = AsyncTestContext.intrinsicMonitorOnSynchronizerDetector();
        var stock = new StockLevel(1, recording(detector));
        stock.reserve(1);
        put(stock);

        assertEquals(1, stock.units());
        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }
}
