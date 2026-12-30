package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.NonParallelCapableClassLoaderDetector;

import java.lang.management.ManagementFactory;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test for PluginLoader.
 *
 * ========================================================================
 * DETECTOR: NonParallelCapableClassLoaderDetector
 *           (DetectorType.NON_PARALLEL_CAPABLE_CLASSLOADER)
 * ========================================================================
 *
 * A class loader that is not registered as parallel capable locks itself for each class.
 *
 * THE BUG:
 *   - PluginLoader: two that depend on each other deadlock
 *
 * THE FIX:
 *   - ParallelPluginLoader: registered, as is each superclass
 */
class PluginLoaderTest {

    /** Asks {@code loader}, which finds nothing: which lock it takes to look is the question. */
    private static void ask(Plugin loader, String name) {
        try {
            loader.loadClass(name);
        } catch (ClassNotFoundException expected) {
            // there are no class files in this example
        }
    }

    // -----------------------------------------------------------------------
    // Part 1: what the bug does. Both threads are inside their first loader before
    // either goes on to the second.
    // -----------------------------------------------------------------------

    @Test
    void twoPluginsDeadlock() throws InterruptedException {
        var bothInside = new CountDownLatch(2);
        Plugin orders = new PluginLoader("orders.");
        Plugin stock = new PluginLoader("stock.");
        orders.dependsOn(waitingFirst(bothInside, stock));
        stock.dependsOn(waitingFirst(bothInside, orders));
        Thread one = new Thread(() -> ask(orders, "stock.Item"));
        Thread other = new Thread(() -> ask(stock, "orders.Order"));
        for (Thread thread : new Thread[] {one, other}) {
            thread.setDaemon(true); // they never end
            thread.start();
        }

        long[] stuck = null;
        for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30); stuck == null && System.nanoTime() < end;) {
            Thread.sleep(20);
            stuck = ManagementFactory.getThreadMXBean().findMonitorDeadlockedThreads();
        }
        assertNotNull(stuck, "each holds its loader and wants the other's");
        assertEquals(2, stuck.length);
    }

    private static Plugin waitingFirst(CountDownLatch bothInside, Plugin next) {
        return new Plugin() {
            @Override
            public void dependsOn(Plugin other) {
                next.dependsOn(other);
            }

            @Override
            public Class<?> loadClass(String name) throws ClassNotFoundException {
                bothInside.countDown();
                try {
                    bothInside.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return next.loadClass(name);
            }
        };
    }

    @Test
    void registeringOnlyTheSubclassDoesNothing() {
        var loader = new RegisteredPluginLoader("orders.");
        assertFalse(RegisteredPluginLoader.ACCEPTED, "PluginLoader is not registered");
        assertFalse(loader.isRegisteredAsParallelCapable());
        assertTrue(new ParallelPluginLoader("orders.").isRegisteredAsParallelCapable());
    }

    // -----------------------------------------------------------------------
    // Part 2: the detector sees it, with one thread and no deadlock.
    // -----------------------------------------------------------------------

    /** Records each load. The agent does this by itself. */
    private static Plugin watched(NonParallelCapableClassLoaderDetector detector, Plugin loader) {
        return new Plugin() {
            @Override
            public void dependsOn(Plugin other) {
                loader.dependsOn(other);
            }

            @Override
            public Class<?> loadClass(String name) throws ClassNotFoundException {
                detector.enterLoad((ClassLoader) loader);
                try {
                    return loader.loadClass(name);
                } finally {
                    detector.exitLoad();
                }
            }
        };
    }

    @Test
    void twoThatAskEachOther_areReported() {
        var detector = new NonParallelCapableClassLoaderDetector();
        Plugin orders = watched(detector, new PluginLoader("orders."));
        Plugin stock = watched(detector, new PluginLoader("stock."));
        orders.dependsOn(stock);
        stock.dependsOn(orders);
        ask(orders, "stock.Item");
        ask(stock, "orders.Order");

        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("crossedLoaders", v.attributes().get("issue"));
        assertEquals(IssueSeverity.HIGH, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 3: under the runner. failOn = MEDIUM turns a shared PluginLoader red.
    // -----------------------------------------------------------------------

    private static final Plugin SHARED = newLoader();

    private static Plugin newLoader() {
        return new ParallelPluginLoader("orders.");
    }

    @AsyncTest(threads = 4, invocations = 10, includes = {DetectorType.NON_PARALLEL_CAPABLE_CLASSLOADER},
               failOn = FailOn.MEDIUM)
    void pluginsUnderTheRunner() {
        ask(watched(AsyncTestContext.nonParallelCapableClassLoaderDetector(), SHARED), "orders.Order");
    }
}
