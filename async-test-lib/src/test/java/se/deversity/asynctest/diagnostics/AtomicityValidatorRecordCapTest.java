package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The validator keeps a bounded number of access records and says how many it dropped (#1987). */
class AtomicityValidatorRecordCapTest {

    @Test
    @DisplayName("records past the bound are dropped and counted, not kept until the heap runs out")
    void recordsPastTheBoundAreDroppedAndCounted() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.limitRecordsForTest(100);

        for (int i = 0; i < 1000; i++) {
            // Writes are never coalesced, so each one is a record of its own.
            validator.recordFieldAccess("counter", i, true, 101L + (i % 2));
        }

        assertEquals(100, validator.retainedAccessRecords(), "the bound holds");
        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertEquals(900, report.droppedRecords, "every record past the bound is counted");
    }

    @Test
    @DisplayName("a run under the bound drops nothing")
    void aRunUnderTheBoundDropsNothing() {
        AtomicityValidator validator = new AtomicityValidator();
        for (int i = 0; i < 50; i++) {
            validator.recordFieldAccess("counter", i, true, 101L + (i % 2));
        }

        assertEquals(50, validator.retainedAccessRecords());
        assertTrue(validator.analyzeAtomicity().droppedRecords == 0);
    }
}
