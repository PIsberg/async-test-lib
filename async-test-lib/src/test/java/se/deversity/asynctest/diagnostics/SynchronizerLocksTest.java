package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** When a synchronizer of the user's own counts as a lock (#2271). */
class SynchronizerLocksTest {

    private final Object mutex = new Object();

    @AfterEach
    void forget() {
        HeldLocks.clear();
    }

    private static boolean guarded() {
        return HeldLocks.lockFingerprint(true) != 0L;
    }

    private static void onAnotherThread(Runnable code) throws InterruptedException {
        Thread thread = new Thread(code);
        thread.start();
        thread.join();
    }

    @Test
    @DisplayName("it guards from the first acquire to the last release")
    void acquiredTwice() {
        SynchronizerLocks.acquired(mutex, 1);
        SynchronizerLocks.acquired(mutex, 1);
        assertTrue(guarded());
        assertFalse(HeldLocks.anyHeld(), "only the lockset counts it");
        SynchronizerLocks.releasing(mutex, 1);
        assertTrue(guarded(), "one acquire is left");
        SynchronizerLocks.releasing(mutex, 1);
        assertFalse(guarded());
    }

    @Test
    @DisplayName("each thread that has it holds the same lock")
    void oneAfterTheOther() throws InterruptedException {
        SynchronizerLocks.acquired(mutex, 1);
        long mine = HeldLocks.lockFingerprint(true);
        SynchronizerLocks.releasing(mutex, 1);
        long[] theirs = new long[1];
        onAnotherThread(() -> {
            SynchronizerLocks.acquired(mutex, 1);
            theirs[0] = HeldLocks.lockFingerprint(true);
        });
        assertEquals(mine, theirs[0]);
    }

    @Test
    @DisplayName("two threads in it at once end that for good")
    void twoAtOnce() throws InterruptedException {
        SynchronizerLocks.acquired(mutex, 1);
        boolean[] second = new boolean[1];
        onAnotherThread(() -> {
            SynchronizerLocks.acquired(mutex, 1);
            second[0] = guarded();
            SynchronizerLocks.releasing(mutex, 1);
        });
        assertFalse(second[0], "the second");
        assertFalse(guarded(), "nor the first");
        SynchronizerLocks.releasing(mutex, 1);
        SynchronizerLocks.acquired(mutex, 1);
        assertFalse(guarded(), "nor anyone after them");
    }

    @Test
    @DisplayName("its own monitor is another lock: the two keep nobody out of each other")
    void notItsMonitor() {
        SynchronizerLocks.acquired(mutex, 1);
        long acquired = HeldLocks.lockFingerprint(true);
        SynchronizerLocks.releasing(mutex, 1);
        long monitor;
        try (HeldLocks.Guard held = HeldLocks.holding(mutex)) {
            monitor = HeldLocks.lockFingerprint(true);
        }
        assertTrue(acquired != 0L && monitor != 0L);
        assertNotEquals(acquired, monitor);
    }

    @Test
    @DisplayName("two that are equal are two locks, and one whose hashCode throws is one too")
    void equalOnes() {
        String one = new String("lock"); // NOPMD - two equal objects are the point
        String other = new String("lock"); // NOPMD
        SynchronizerLocks.acquired(one, 1);
        long first = HeldLocks.lockFingerprint(true);
        SynchronizerLocks.releasing(one, 1);
        SynchronizerLocks.acquired(other, 1);
        assertNotEquals(first, HeldLocks.lockFingerprint(true));
        SynchronizerLocks.releasing(other, 1);
        assertDoesNotThrow(() -> SynchronizerLocks.acquired(new Object() {
            @Override
            public int hashCode() {
                throw new IllegalStateException("not to be asked");
            }
        }, 1));
    }

    @Test
    @DisplayName("two acquires of one and a release of two end it")
    void releasedInOne() throws InterruptedException {
        SynchronizerLocks.acquired(mutex, 1);
        SynchronizerLocks.acquired(mutex, 1);
        SynchronizerLocks.releasing(mutex, 2);
        assertFalse(guarded());
        boolean[] next = new boolean[1];
        onAnotherThread(() -> {
            SynchronizerLocks.acquired(mutex, 0); // an argument the synchronizer ignores
            next[0] = guarded();
            SynchronizerLocks.releasing(mutex, 0);
        });
        assertTrue(next[0], "the next thread finds it free");
        SynchronizerLocks.acquired(mutex, 1);
        assertTrue(guarded());
    }

    @Test
    @DisplayName("one never released guards nothing once it is gone, or once another run starts")
    void neverReleased() throws InterruptedException {
        Object gate = new Object();
        WeakReference<Object> gone = new WeakReference<>(gate);
        SynchronizerLocks.acquired(gate, 1);
        assertTrue(guarded());
        gate = null;
        for (int i = 0; i < 100 && gone.get() != null; i++) {
            System.gc();
            Thread.sleep(10);
        }
        assertEquals(null, gone.get(), "collected");
        assertFalse(guarded());

        SynchronizerLocks.acquired(mutex, 1);
        SynchronizerLocks.clear();
        assertFalse(guarded());
        SynchronizerLocks.acquired(mutex, 1);
        assertTrue(guarded(), "the new run follows it anew");
    }

    @Test
    @DisplayName("a release by another thread ends it too, and one by nobody's holder changes nothing")
    void releasedByAnother() throws InterruptedException {
        SynchronizerLocks.releasing(mutex, 1);
        SynchronizerLocks.acquired(mutex, 1);
        assertTrue(guarded());
        onAnotherThread(() -> SynchronizerLocks.releasing(mutex, 1));
        assertFalse(guarded());
    }
}
