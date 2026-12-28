package se.deversity.asynctest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

        assertEquals(1, taken, "construction takes none and the sweep shares one between both detectors "
                + "(three before #1830); none would mean the detectors never read it");
    }

    @Test
    @DisplayName("a run that times out reads one thread dump for the one it prints and for its findings (#2312)")
    void aTimedOutRunSharesOneDump() throws ReflectiveOperationException {
        AsyncTestConfig config = AsyncTestConfig.builder()
                .includes(new DetectorType[] {DetectorType.DEADLOCKS})
                .threads(2).invocations(1).timeoutMs(500).licenseMockMode(true).build();
        new AsyncTestContext(config); // the per-JVM capability dump, cached from here on
        CountDownLatch never = new CountDownLatch(1);

        long before = dumpsTaken();
        AssertionError timeout = assertThrows(AssertionError.class, () -> AsyncTestRunner.run(config, never::await));
        long taken = dumpsTaken() - before;

        assertTrue(timeout.getMessage().contains("timed out"), timeout.getMessage());
        assertEquals(1, taken, "two would let the dump and the finding below it disagree; none would mean "
                + "that the dump did not look at virtual threads");
    }
}
