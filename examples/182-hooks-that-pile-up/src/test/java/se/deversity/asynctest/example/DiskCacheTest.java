package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.ShutdownHookMisuseDetector;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test for DiskCache.
 *
 * ========================================================================
 * DETECTOR: ShutdownHookMisuseDetector (DetectorType.SHUTDOWN_HOOK_MISUSE)
 * ========================================================================
 *
 * The JVM holds a shutdown hook, and what it refers to, until it is removed.
 *
 * THE BUG:
 *   - DiskCache.closeAndForgetTheHook: the hook stays, and with it the cache
 *
 * THE FIX:
 *   - DiskCache.close: removes it
 */
class DiskCacheTest {

    // -----------------------------------------------------------------------
    // Part 1: what the bug does.
    // -----------------------------------------------------------------------

    @Test
    void aClosedCacheIsNeverCollected() throws InterruptedException {
        List<Thread> left = new ArrayList<>();
        DiskCache.Hooks noted = new DiskCache.Hooks() {
            @Override
            public void add(Thread hook) {
                left.add(hook);
                DiskCache.Hooks.OF_THE_JVM.add(hook);
            }

            @Override
            public void remove(Thread hook) {
                left.remove(hook);
                DiskCache.Hooks.OF_THE_JVM.remove(hook);
            }
        };
        WeakReference<DiskCache> removed = opened(noted);
        removed.get().close();
        assertNull(afterCollections(removed), "nothing refers to it");

        WeakReference<DiskCache> forgotten = opened(DiskCache.Hooks.OF_THE_JVM);
        forgotten.get().closeAndForgetTheHook();
        assertNotNull(afterCollections(forgotten), "the JVM refers to its hook, and that to the cache");
        assertTrue(left.isEmpty());
    }

    private static WeakReference<DiskCache> opened(DiskCache.Hooks hooks) {
        return new WeakReference<>(new DiskCache(hooks));
    }

    private static DiskCache afterCollections(WeakReference<DiskCache> cache) throws InterruptedException {
        for (int i = 0; i < 50 && cache.get() != null; i++) {
            System.gc();
            Thread.sleep(10);
        }
        return cache.get();
    }

    // -----------------------------------------------------------------------
    // Part 2: the detector sees it.
    // -----------------------------------------------------------------------

    /** Records each hook. The agent does this by itself. These do not reach the JVM, which would keep them. */
    private static DiskCache.Hooks watchedBy(ShutdownHookMisuseDetector detector) {
        return new DiskCache.Hooks() {
            @Override
            public void add(Thread hook) {
                detector.recordRegistered(hook);
            }

            @Override
            public void remove(Thread hook) {
                detector.recordRemoved(hook);
            }
        };
    }

    @Test
    void closeAndForgetTheHook_isReported() {
        var detector = new ShutdownHookMisuseDetector();
        for (int round = 0; round < 3; round++) {
            detector.markInvocationStart();
            new DiskCache(watchedBy(detector)).closeAndForgetTheHook();
        }

        var v = detector.analyze().structuredViolations.get(0);
        assertEquals(3, v.attributes().get("hooks"));
        assertEquals(IssueSeverity.MEDIUM, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 3: under the runner. failOn = MEDIUM turns closeAndForgetTheHook red.
    // -----------------------------------------------------------------------

    private static void done(DiskCache cache) {
        cache.close();
    }

    @AsyncTest(threads = 4, invocations = 5, includes = {DetectorType.SHUTDOWN_HOOK_MISUSE},
               failOn = FailOn.MEDIUM)
    void cachesUnderTheRunner() {
        DiskCache cache = new DiskCache(watchedBy(AsyncTestContext.shutdownHookMisuseDetector()));
        cache.put("key", new byte[8]);
        done(cache);
    }
}
