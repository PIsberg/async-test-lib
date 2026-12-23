package se.deversity.asynctest.telemetry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicIntegerArray;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Pins what the runner is told about an agent {@code includes=} entry that wove nothing (#2044): a
 * misspelt entry made a probe's run silently clean, read as "no finding".
 */
class IncludesWovenTest {

    @AfterEach
    void forget() {
        TelemetryRegistry.resetIncludesForTesting();
    }

    @Test
    @DisplayName("an includes entry that matched no woven class is named once, a matched one never")
    void anUnmatchedIncludeIsNamedOnce() {
        List<String> includes = List.of("com.example", "com.jcraft.cxf");
        AtomicIntegerArray counts = new AtomicIntegerArray(2);
        TelemetryRegistry.includesWoven(includes, prefix -> counts.get(includes.indexOf(prefix)));
        counts.incrementAndGet(0);

        assertEquals(List.of("com.jcraft.cxf"), TelemetryRegistry.claimUnmatchedIncludes());
        assertEquals(List.of(), TelemetryRegistry.claimUnmatchedIncludes(),
                "a suite hears about one entry once, not once per test");
    }

    @Test
    @DisplayName("an entry woven after an earlier run is not named")
    void anEntryWovenLaterIsNotNamed() {
        AtomicIntegerArray counts = new AtomicIntegerArray(1);
        TelemetryRegistry.includesWoven(List.of("com.later"), prefix -> counts.get(0));
        counts.incrementAndGet(0);

        assertEquals(List.of(), TelemetryRegistry.claimUnmatchedIncludes());
    }

    @Test
    @DisplayName("no includes, or no agent, names nothing")
    void nothingRegisteredNamesNothing() {
        assertEquals(List.of(), TelemetryRegistry.claimUnmatchedIncludes());
    }
}
