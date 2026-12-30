package se.deversity.asynctest.runner;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the line a clean run prints when the agent ran without the options that analyse more
 * (#2045). In eight libraries the default agent reported nothing for a defect that
 * {@code fields=true} or {@code collections=true} named at FACT, and the silence was read as
 * "nothing there".
 */
class CleanRunModeHintTest {

    @Test
    @DisplayName("the default mode's clean run names both options and what each would analyse")
    void theDefaultModeNamesBothOptions() {
        String hint = RunReporter.cleanRunModeHint(Set.of("fields", "collections"));

        assertTrue(hint.contains("fields=true") && hint.contains("collections=true"), hint);
        assertTrue(hint.contains("plain field") && hint.contains("interrupt"), hint);
    }

    @Test
    @DisplayName("with fields=true only collections=true is named")
    void onlyTheMissingOptionIsNamed() {
        String hint = RunReporter.cleanRunModeHint(Set.of("collections"));

        assertTrue(hint.contains("collections=true"), hint);
        assertTrue(!hint.contains("fields=true"), hint);
        assertTrue(!hint.contains("lock calls"), "fields=true weaves the lock calls (#1869): " + hint);
    }

    @Test
    @DisplayName("a clean run with fields=true names what brings back a race the slower code hides (#2334)")
    void theSlowerCodeIsNamedWithBothWaysOut() {
        String hint = RunReporter.slowerCodeHint(AsyncTestConfig.builder().build(), true);

        assertTrue(hint.contains("uninstrumentedRounds = N") && hint.contains("-Dasync-test.uninstrumentedRounds=N")
                && hint.contains("controlledSchedule = true"), hint);
    }

    @Test
    @DisplayName("a run without woven fields, or that already uses one of the two, is not told")
    void theSlowerCodeIsNotNamedWhereItIsAnswered() {
        assertEquals("", RunReporter.slowerCodeHint(AsyncTestConfig.builder().build(), false));
        assertEquals("", RunReporter.slowerCodeHint(AsyncTestConfig.builder().uninstrumentedRounds(10).build(), true));
        assertEquals("", RunReporter.slowerCodeHint(AsyncTestConfig.builder().controlledSchedule(true).build(), true));
    }

    @Test
    @DisplayName("with every option set, or no agent, nothing is printed")
    void nothingWhenEveryOptionIsSet() {
        assertEquals("", RunReporter.cleanRunModeHint(Set.of()));
    }
}
