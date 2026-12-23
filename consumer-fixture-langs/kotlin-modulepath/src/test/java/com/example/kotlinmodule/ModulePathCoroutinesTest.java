package com.example.kotlinmodule;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;

import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A lost update between two coroutines on one thread is reported where the fixture, kotlin stdlib,
 * kotlinx and the library are all named modules, and its Mutex-guarded twin is not (#1572). The
 * agent has to open {@code kotlin.coroutines.jvm.internal} in the real {@code kotlin.stdlib} for it.
 */
public class ModulePathCoroutinesTest {

    private static AsyncFindings findings;

    private final ModuleCoroutines coroutines = new ModuleCoroutines();

    @BeforeAll
    static void collect() {
        findings = AsyncFindings.collect();
    }

    @Test
    public void everythingIsANamedModule() {
        assertEquals("com.example.kotlinmodule", ModuleCoroutines.class.getModule().getName());
        assertEquals("kotlin.stdlib", kotlin.Unit.class.getModule().getName());
        assertEquals("kotlinx.coroutines.core", kotlinx.coroutines.Job.class.getModule().getName());
        assertEquals("se.deversity.asynctest", AsyncTest.class.getModule().getName());
    }

    @AsyncTest(threads = 4, invocations = 8, failOn = FailOn.NONE, licenseMockMode = true,
            timeoutMs = 60_000, includes = DetectorType.ATOMICITY_VIOLATIONS)
    public void twoCoroutinesLoseAnUpdate() {
        int total = coroutines.loseAnUpdate();
        assertTrue(total < 2 * ModuleCoroutines.STEPS, "the update was not lost, so nothing was measured: " + total);
    }

    @AsyncTest(threads = 4, invocations = 8, failOn = FailOn.NONE, licenseMockMode = true,
            timeoutMs = 60_000, includes = DetectorType.ATOMICITY_VIOLATIONS)
    public void twoCoroutinesHoldAMutex() {
        assertEquals(2 * ModuleCoroutines.STEPS, coroutines.holdAMutex());
    }

    @AfterAll
    static void onlyTheLostUpdateIsReported() {
        try {
            String atomicity = findings.violationsFrom("AtomicityValidator").stream()
                    .map(v -> v.message() + " " + v.attributes()).collect(Collectors.joining("\n"));
            assertTrue(atomicity.contains("LostBox.n: lost update across a suspension"),
                    "two coroutines on one thread lost an update across a suspension: " + atomicity);
            assertFalse(atomicity.contains("GuardedBox.n"),
                    "the Mutex held across the suspension kept the other coroutine out: " + atomicity);
        } finally {
            findings.close();
        }
    }
}
