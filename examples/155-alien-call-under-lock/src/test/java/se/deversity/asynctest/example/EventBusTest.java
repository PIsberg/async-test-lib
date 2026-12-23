package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.AlienCallUnderLockDetector;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.example.service.EventBus;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test for EventBus.
 *
 * ========================================================================
 * DETECTOR: AlienCallUnderLockDetector (DetectorType.ALIEN_CALL_UNDER_LOCK)
 * ========================================================================
 *
 * A bus that calls its listeners inside its own monitor lends that monitor
 * to code it does not control. A listener that writes to an audit log
 * takes the log's lock under the bus's; a thread that holds the log's lock
 * and then subscribes takes them in the other order, and the two deadlock.
 * No single test runs both orders, so LOCK_ORDER does not see it.
 *
 * THE BUG:
 *   - listeners called inside synchronized (this)
 *
 * THE FIX:
 *   - copy the listener list under the monitor, call after releasing it
 */
class EventBusTest {

    /** Brackets each listener call for the detector. */
    private static EventBus.Probe recording(AlienCallUnderLockDetector d) {
        return new EventBus.Probe() {
            @Override
            public void beforeListener(EventBus bus) {
                d.enterCallback(bus, "audit listener");
            }

            @Override
            public void afterListener() {
                d.exitCallback();
            }
        };
    }

    /** A listener that appends to an audit log guarded by the log's own lock. */
    private static final class AuditLog {
        private final AlienCallUnderLockDetector detector;
        private final AtomicInteger lines = new AtomicInteger();

        AuditLog(AlienCallUnderLockDetector detector) {
            this.detector = detector;
        }

        void append(String event) {
            synchronized (this) {
                detector.recordLockAcquired(this);
                lines.incrementAndGet();
            }
        }
    }

    private static List<Object> issues(AlienCallUnderLockDetector d) {
        return d.analyze().structuredViolations.stream().map(v -> v.attributes().get("issue")).toList();
    }

    // -----------------------------------------------------------------------
    // Part 1: the bug. The audit listener runs inside the bus's monitor.
    // -----------------------------------------------------------------------

    @Test
    void closedCall_listenerTakesItsLockUnderTheBus() {
        var detector = new AlienCallUnderLockDetector();
        var bus = EventBus.closedCalls(recording(detector));
        var log = new AuditLog(detector);
        bus.subscribe(log::append);

        bus.publish("order-placed");

        assertEquals(1, log.lines.get());
        assertEquals(List.of("externalLock"), issues(detector), detector.analyze()::toString);
        assertEquals(IssueSeverity.HIGH, detector.analyze().structuredViolations.get(0).severity());
    }

    // -----------------------------------------------------------------------
    // Part 2: the fix. The same listener and the same probes, an open call.
    // -----------------------------------------------------------------------

    @Test
    void openCall_isSilent() {
        var detector = new AlienCallUnderLockDetector();
        var bus = EventBus.openCalls(recording(detector));
        var log = new AuditLog(detector);
        bus.subscribe(log::append);

        bus.publish("order-placed");

        assertEquals(1, log.lines.get());
        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    // -----------------------------------------------------------------------
    // Part 3: a pure listener under the monitor is not a finding: it takes
    // no lock, does not block and does not call back.
    // -----------------------------------------------------------------------

    @Test
    void closedCall_pureListenerIsSilent() {
        var detector = new AlienCallUnderLockDetector();
        var bus = EventBus.closedCalls(recording(detector));
        var seen = new AtomicInteger();
        bus.subscribe(e -> seen.incrementAndGet());

        bus.publish("order-placed");

        assertEquals(1, seen.get());
        assertTrue(issues(detector).isEmpty(), detector.analyze()::toString);
    }

    // -----------------------------------------------------------------------
    // Part 4: under the runner. Every worker publishes on a shared open-call
    // bus; failOn = HIGH fails the test on a finding, so switching SHARED to
    // EventBus.closedCalls turns it red.
    // -----------------------------------------------------------------------

    private static final EventBus SHARED = EventBus.openCalls(new EventBus.Probe() {
        @Override
        public void beforeListener(EventBus bus) {
            AsyncTestContext.alienCallUnderLockDetector().enterCallback(bus, "audit listener");
        }

        @Override
        public void afterListener() {
            AsyncTestContext.alienCallUnderLockDetector().exitCallback();
        }
    });

    private static final Object SHARED_LOG = new Object();

    static {
        SHARED.subscribe(e -> {
            synchronized (SHARED_LOG) {
                AsyncTestContext.alienCallUnderLockDetector().recordLockAcquired(SHARED_LOG);
            }
        });
    }

    @AsyncTest(threads = 4, invocations = 25, includes = DetectorType.ALIEN_CALL_UNDER_LOCK,
               failOn = FailOn.HIGH)
    void publishUnderTheRunner() {
        SHARED.publish("tick");
    }
}
