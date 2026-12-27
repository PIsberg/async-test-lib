package se.deversity.asynctest.example;

import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Demonstrates the BoxedPrimitiveLockDetector (Phase 12).
 *
 * THE BUG: A session registry uses a shared Integer (the session count,
 * range 0–127) as a lock object. The JVM caches all Integer.valueOf()
 * results in the range -128..127, so any other code that happens to
 * synchronize on Integer.valueOf(N) for the same N shares your monitor —
 * causing surprising contention with completely unrelated code.
 *
 * WHY @Test PASSES: With only one logical "test" thread the synchronization
 * always succeeds and the counter increments correctly.
 *
 * WHY @AsyncTest DETECTS THE BUG: The detector identifies the lock
 * object as a cached Integer and reports the hazard immediately.
 */
class BoxedPrimitiveLockTest {

    static class SessionRegistry {
        private final AtomicInteger sessionCount = new AtomicInteger(0);

        // Buggy: locks on a cached Integer — JVM-global shared monitor
        int registerSession(String userId) {
            Integer lockObj = sessionCount.get(); // cached Integer (0-127)
            synchronized (lockObj) {              // BUG: this lock is shared globally!
                return sessionCount.incrementAndGet();
            }
        }

        // Fixed: dedicated lock object
        private final Object lock = new Object();
        int registerSessionFixed(String userId) {
            synchronized (lock) {
                return sessionCount.incrementAndGet();
            }
        }
    }

    /** The registry the workers of the @AsyncTest methods share. */
    private final SessionRegistry sharedRegistry = new SessionRegistry();

    // =========================================================================
    // Part 1: @Test — passes, gives false confidence
    // =========================================================================

    @Test
    void part1_registerSession_singleThread() {
        SessionRegistry registry = new SessionRegistry();
        int id1 = registry.registerSession("alice");
        int id2 = registry.registerSession("bob");
        assertEquals(1, id1);
        assertEquals(2, id2);
    }

    // =========================================================================
    // Part 2: @AsyncTest, where the detector reports the bug
    // =========================================================================

    /**
     * Four workers register sessions in one registry. The lock each of them takes is the Integer that
     * holds the count, which every class in the JVM shares.
     */
    @Disabled("Remove @Disabled to see the bug reported by BoxedPrimitiveLockDetector")
    @AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
            includes = DetectorType.BOXED_PRIMITIVE_LOCK)
    void part2_detectsBoxedPrimitiveLock() {
        Integer lockObj = sharedRegistry.sessionCount.get(); // what registerSession() locks on
        AsyncTestContext.boxedPrimitiveLockDetector()
                .recordLockAcquire(lockObj, Thread.currentThread(), "SessionRegistry.registerSession");
        sharedRegistry.registerSession("alice");
    }

    // =========================================================================
    // Part 3: Fixed — dedicated private lock object
    // =========================================================================

    @Test
    void part3_fixed_dedicatedLock() throws Exception {
        SessionRegistry registry = new SessionRegistry();
        int threads = 4;
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(threads);
        AtomicInteger lastId = new AtomicInteger();
        for (int i = 0; i < threads; i++) {
            String user = "user-" + i;
            new Thread(() -> {
                lastId.set(registry.registerSessionFixed(user));
                latch.countDown();
            }).start();
        }
        latch.await();
        assertEquals(threads, lastId.get() > 0 ? registry.sessionCount.get() : -1);
    }

    /** The same run on the fixed code, with the same detector listening: no finding. */
    @AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
            includes = DetectorType.BOXED_PRIMITIVE_LOCK)
    void part3_fixed_dedicatedLock_concurrent() {
        AsyncTestContext.boxedPrimitiveLockDetector()
                .recordLockAcquire(sharedRegistry.lock, Thread.currentThread(), "SessionRegistry.registerSessionFixed");
        sharedRegistry.registerSessionFixed("alice");
    }
}
