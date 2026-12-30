package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A compare-and-set that failed because the equal value it expected is another object (#2332). */
@SuppressWarnings({"removal", "StringOperationCanBeSimplified"}) // two objects that are equal is what this is about
class AtomicReferenceValueIdentityCasDetectorTest {

    private final AtomicReferenceValueIdentityCasDetector detector = new AtomicReferenceValueIdentityCasDetector();

    private List<Violation> findings() {
        return detector.analyze().structuredViolations;
    }

    private void refused(Object expected, Object actual) {
        detector.recordRefused("AtomicReference", expected, actual);
    }

    @Test
    void anEqualNumberInAnotherBoxIsReported() {
        for (int i = 0; i < 2; i++) {
            refused(new Integer(1000), new Integer(1000));
        }

        assertEquals(1, findings().size(), findings()::toString);
        Violation v = findings().get(0);
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertEquals("Integer", v.attributes().get("valueType"));
        assertEquals(2L, v.attributes().get("times"));
        assertTrue(v.message().contains("an AtomicReference<Integer> at AtomicReferenceValueIdentityCasDetectorTest.refused("), v::message);
        assertTrue(detector.analyze().toString().contains("AtomicInteger"), "the report names the fix");
    }

    @Test
    void soAreTheOtherValueTypes() {
        refused(new String("open"), new String("open"));
        refused(new BigDecimal("1.5"), new BigDecimal("1.5"));
        refused(LocalDate.of(2026, 12, 30), LocalDate.of(2026, 12, 30));
        refused(Optional.of(new Long(1000)), Optional.of(new Long(1000)));

        assertEquals(List.of("BigDecimal", "LocalDate", "Optional", "String"),
                findings().stream().map(v -> v.attributes().get("valueType")).toList());
    }

    @Test
    void theReportNeverShowsTheValue() {
        refused(new String("hunter2"), new String("hunter2"));

        assertFalse(detector.analyze().toString().contains("hunter2"));
        assertFalse(findings().toString().contains("hunter2"));
    }

    @Test
    void anotherValueIsOrdinaryContention() {
        refused(new Integer(1000), new Integer(1001));
        refused(null, new Integer(1000));
        refused(new Integer(1000), null);

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void anObjectThatWasInAReferenceMayLoseToAnEqualOne() {
        Integer read = new Integer(1000);
        detector.recordInReference(read);
        refused(read, new Integer(1000)); // replaced since, and the loop reads again

        assertTrue(findings().isEmpty(), findings()::toString);
        assertFalse(detector.analyze().hasIssues());
    }

    @Test
    void theEqualsOfAProgramsOwnClassIsNeverCalled() {
        AtomicInteger calls = new AtomicInteger();
        record Name(AtomicInteger calls) {
            @Override
            public boolean equals(Object other) {
                calls.incrementAndGet();
                return true;
            }

            @Override
            public int hashCode() {
                return 1;
            }
        }
        refused(new Name(calls), new Name(calls));
        refused(Optional.of(new Name(calls)), Optional.of(new Name(calls)));

        assertEquals(0, calls.get());
        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void nothingIsJudgedOnceTooManyAreKnown() {
        for (int i = 0; i <= AtomicReferenceValueIdentityCasDetector.MAX_KNOWN; i++) {
            detector.recordInReference(new Integer(i));
        }
        refused(new Integer(1000), new Integer(1000)); // the first may have been one of the many

        assertTrue(findings().isEmpty(), findings()::toString);
    }
}
