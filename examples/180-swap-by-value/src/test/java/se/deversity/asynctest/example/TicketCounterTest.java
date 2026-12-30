package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.AtomicReferenceValueIdentityCasDetector;
import se.deversity.asynctest.diagnostics.IssueSeverity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test for TicketCounter.
 *
 * ========================================================================
 * DETECTOR: AtomicReferenceValueIdentityCasDetector
 *           (DetectorType.ATOMIC_REFERENCE_VALUE_IDENTITY_CAS)
 * ========================================================================
 *
 * An AtomicReference compares objects, and a number boxed again is another one.
 *
 * THE BUG:
 *   - TicketCounter.sellOnceByValue: works to 127, then never again
 *
 * THE FIX:
 *   - TicketCounter.sellOnce: expects the object it read
 */
class TicketCounterTest {

    private static TicketCounter.Swaps watchedBy(AtomicReferenceValueIdentityCasDetector detector) {
        return new TicketCounter.Swaps() {
            @Override
            public void read(Object value) {
                detector.recordInReference(value);
            }

            @Override
            public void refused(Object expected, Object actual) {
                detector.recordRefused("AtomicReference", expected, actual);
            }
        };
    }

    // -----------------------------------------------------------------------
    // Part 1: what the bug does, on one thread.
    // -----------------------------------------------------------------------

    @Test
    void theCounterStopsAt128() {
        var counter = new TicketCounter(0, watchedBy(new AtomicReferenceValueIdentityCasDetector()));
        for (int i = 0; i < 200; i++) {
            counter.sellOnceByValue();
        }
        assertEquals(128, counter.sold(), "200 were sold");
    }

    @Test
    void theFixedOneCountsOn() {
        var counter = new TicketCounter(0, watchedBy(new AtomicReferenceValueIdentityCasDetector()));
        for (int i = 0; i < 200; i++) {
            assertTrue(counter.sellOnce());
        }
        assertEquals(200, counter.sold());
    }

    // -----------------------------------------------------------------------
    // Part 2: the detector sees it.
    // -----------------------------------------------------------------------

    @Test
    void sellOnceByValue_isReported() {
        var detector = new AtomicReferenceValueIdentityCasDetector();
        var counter = new TicketCounter(1000, watchedBy(detector));
        assertFalse(counter.sellOnceByValue(), "nobody else is there");

        var v = detector.analyze().structuredViolations.get(0);
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertEquals("Integer", v.attributes().get("valueType"));
        assertTrue(v.message().contains("the value there equals the one expected"), v::message);
    }

    // -----------------------------------------------------------------------
    // Part 3: under the runner. failOn = HIGH turns sellOnceByValue red.
    // -----------------------------------------------------------------------

    private static final TicketCounter SHOP = new TicketCounter(1000, new TicketCounter.Swaps() {
        @Override
        public void read(Object value) {
            AsyncTestContext.atomicReferenceValueIdentityCasDetector().recordInReference(value);
        }

        @Override
        public void refused(Object expected, Object actual) {
            AsyncTestContext.atomicReferenceValueIdentityCasDetector().recordRefused("AtomicReference", expected, actual);
        }
    });

    private static void sellOne() {
        SHOP.sellOnce(); // one that loses to another seller is no bug
    }

    @AsyncTest(threads = 4, invocations = 10, includes = {DetectorType.ATOMIC_REFERENCE_VALUE_IDENTITY_CAS},
               failOn = FailOn.HIGH)
    void sellersUnderTheRunner() {
        sellOne();
    }
}
