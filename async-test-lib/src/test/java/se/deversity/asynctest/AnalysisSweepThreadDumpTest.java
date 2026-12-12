package se.deversity.asynctest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One analysis pass shares one thread dump between DEADLOCKS and STATIC_INIT_DEADLOCK (#1830).
 * The count is read through reflection, as the counter is package-private to the detectors.
 */
class AnalysisSweepThreadDumpTest {

    private static long dumpsTaken() throws ReflectiveOperationException {
        Method dumps = Class.forName("se.deversity.asynctest.diagnostics.VirtualThreadLockGraph")
                .getDeclaredMethod("dumpsTaken");
        dumps.setAccessible(true);
        return (long) dumps.invoke(null);
    }

    @Test
    @DisplayName("building both detectors and analysing a run takes at most one thread dump (#1830)")
    void aRunsAnalysisSharesOneDump() throws ReflectiveOperationException {
        AsyncTestConfig config = AsyncTestConfig.builder()
                .includes(new DetectorType[] {DetectorType.DEADLOCKS, DetectorType.STATIC_INIT_DEADLOCK})
                .useVirtualThreads(true).licenseMockMode(true).build();
        new AsyncTestContext(config); // the per-JVM capability dump, cached from here on

        long before = dumpsTaken();
        AsyncTestContext context = new AsyncTestContext(config);
        context.analyzeAllNamed();
        long taken = dumpsTaken() - before;

        assertTrue(taken <= 1, "construction takes none and the sweep shares one between both detectors; took "
                + taken + " (three before #1830)");
    }
}
