package se.deversity.asynctest.runner;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the line naming an agent {@code includes=} entry that wove nothing (#2044, #2066). It goes to
 * stderr beside the reports: as a log event, a build binding {@code slf4j-nop}, as the Jedis probe
 * does, never showed it.
 */
class UnmatchedIncludesLineTest {

    @Test
    @DisplayName("each unmatched entry is named with the test and what to check")
    void eachUnmatchedEntryIsNamed() {
        String line = RunReporter.unmatchedIncludesLine("borrow", List.of("redis.clients.jediss"));

        assertTrue(line.startsWith("[AsyncTest] "), line);
        assertTrue(line.contains("includes=redis.clients.jediss") && line.contains("borrow"), line);
        assertTrue(line.contains("woven no class"), line);
    }

    @Test
    @DisplayName("no unmatched entry prints nothing")
    void nothingUnmatchedPrintsNothing() {
        assertEquals("", RunReporter.unmatchedIncludesLine("borrow", List.of()));
    }
}
