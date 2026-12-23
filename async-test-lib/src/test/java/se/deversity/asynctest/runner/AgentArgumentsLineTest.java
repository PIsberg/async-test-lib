package se.deversity.asynctest.runner;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the line that says how the agent was attached when it made the reports above it (#2047). Which
 * options were on decides what is reported, and a report read in a CI log did not say.
 */
class AgentArgumentsLineTest {

    @Test
    @DisplayName("the arguments are quoted as the -javaagent option takes them")
    void theArgumentsAreReadyToPaste() {
        String line = RunReporter.agentArgumentsLine("fields=true,includes=com.acme;org.lib");

        assertTrue(line.contains("-javaagent:<async-test-agent jar>=fields=true,includes=com.acme;org.lib ."), line);
        assertTrue(line.contains("once per JVM"), line);
    }

    @Test
    @DisplayName("an agent attached without arguments says so")
    void noArguments() {
        assertTrue(RunReporter.agentArgumentsLine("").contains("no arguments"));
    }

    @Test
    @DisplayName("without an agent there is nothing to say")
    void noAgent() {
        assertEquals("", RunReporter.agentArgumentsLine(null));
    }
}
