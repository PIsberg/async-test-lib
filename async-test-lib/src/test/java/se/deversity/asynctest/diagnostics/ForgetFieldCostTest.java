package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Forgetting a field managed by an atomic updater or a {@code VarHandle} costs one scan, not one per
 * access (#1630).
 *
 * <p>The telemetry bridge drops every access of such a field and calls {@code forgetField} for each
 * one, so a field the code under test touches a million times was forgotten a million times, and
 * each forget scanned the per-instance lock map. On the H2 probe that scan, on the one drain
 * thread, held the ring buffer full: producers spinning in {@code publish} took 73% of the samples
 * and a body cost about 330 ms.
 */
class ForgetFieldCostTest {

    private static final String FIELD = "com.example.Page.state";

    static final class Page {
        int state;
    }

    @Test
    @DisplayName("forgetting a field again, with nothing recorded about it since, does not scan again")
    void aRepeatForgetIsFree() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        for (int i = 0; i < 100; i++) {
            validator.recordFieldAccessOn(new Page(), FIELD, i, true);
        }
        validator.forgetField(FIELD);
        long afterFirst = validator.forgetScans();
        for (int i = 0; i < 1000; i++) {
            validator.forgetField(FIELD);
        }
        assertEquals(1, afterFirst, "the first forget clears what was recorded");
        assertEquals(afterFirst, validator.forgetScans(), "and the next thousand find nothing to clear");
        assertEquals(0, validator.retainedAccessRecords());
    }

    @Test
    @DisplayName("a field recorded again after it was forgotten is forgotten again")
    void aFieldRecordedAgainIsForgottenAgain() throws Exception {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        validator.forgetField(FIELD);
        Page shared = new Page();
        Thread[] writers = new Thread[2];
        for (int i = 0; i < 2; i++) {
            int value = i;
            writers[i] = new Thread(() -> validator.recordFieldAccessOn(shared, FIELD, value, true));
            writers[i].start();
        }
        for (Thread writer : writers) {
            writer.join();
        }
        assertTrue(validator.retainedAccessRecords() > 0, "the cooperative path still records it");
        validator.forgetField(FIELD);
        assertEquals(0, validator.retainedAccessRecords(), "and the next forget clears it");
        assertFalse(validator.analyzeAtomicity().hasIssues());
    }
}
