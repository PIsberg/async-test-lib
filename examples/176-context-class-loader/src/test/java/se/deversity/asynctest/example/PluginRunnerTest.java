package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.ThreadContextClassLoaderLeakDetector;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Test for PluginRunner.
 *
 * ========================================================================
 * DETECTOR: ThreadContextClassLoaderLeakDetector (DetectorType.THREAD_CONTEXT_CLASSLOADER_LEAK)
 * ========================================================================
 *
 * The context class loader is a setting of the thread, and a pool thread runs the next task with it.
 *
 * THE BUG:
 *   - PluginRunner.runAndForget: the plugin's class loader stays on the thread
 *
 * THE FIX:
 *   - PluginRunner.run: the old one is put back in a finally
 */
class PluginRunnerTest {

    private final ClassLoader plugin = new URLClassLoader("reports", new URL[0], getClass().getClassLoader());
    private final PluginRunner runner = new PluginRunner(plugin);

    private static ClassLoader current() {
        return Thread.currentThread().getContextClassLoader();
    }

    // -----------------------------------------------------------------------
    // Part 1: the plugin sees its own class loader, whichever method runs it.
    // -----------------------------------------------------------------------

    @Test
    void bothGiveThePluginItsLoader() throws Exception {
        try (var pool = Executors.newSingleThreadExecutor()) {
            assertSame(plugin, pool.submit(() -> runner.run(PluginRunnerTest::current)).get());
            assertSame(plugin, pool.submit(() -> runner.runAndForget(PluginRunnerTest::current)).get());
        }
    }

    // -----------------------------------------------------------------------
    // Part 2: the bug.
    // -----------------------------------------------------------------------

    @Test
    void runAndForget_isSeenByTheNextTask() throws Exception {
        try (var pool = Executors.newSingleThreadExecutor()) {
            pool.submit(() -> runner.run(() -> "a report")).get();
            assertNotSame(plugin, pool.submit(PluginRunnerTest::current).get());

            pool.submit(() -> runner.runAndForget(() -> "a report")).get();
            assertSame(plugin, pool.submit(PluginRunnerTest::current).get(), "this task never asked for the plugin");
        }
    }

    @Test
    void runAndForget_isReported() {
        var detector = new ThreadContextClassLoaderLeakDetector();
        var before = current();
        detector.recordTaskStart();
        try {
            runner.runAndForget(() -> "a report");
        } finally {
            detector.recordTaskEnd();
            Thread.currentThread().setContextClassLoader(before); // for the next test on this thread
        }

        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("URLClassLoader 'reports'", v.attributes().get("after"));
        assertEquals(IssueSeverity.HIGH, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 3: under the runner. The body is the task, so nothing is recorded, and
    // failOn = HIGH turns runAndForget red.
    // -----------------------------------------------------------------------

    private String run() {
        return runner.run(() -> "a report");
    }

    @AsyncTest(threads = 4, invocations = 5, includes = {DetectorType.THREAD_CONTEXT_CLASSLOADER_LEAK},
               failOn = FailOn.HIGH)
    void pluginsUnderTheRunner() {
        assertEquals("a report", run());
    }
}
