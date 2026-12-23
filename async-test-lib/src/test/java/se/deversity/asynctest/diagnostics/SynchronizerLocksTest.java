package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.util.concurrent.CountDownLatch;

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

    private static void release(Object synchronizer, boolean free) {
        SynchronizerLocks.releasing(synchronizer);
        SynchronizerLocks.released(synchronizer, free);
    }

    private static void onAnotherThread(Runnable code) throws InterruptedException {
        Thread thread = new Thread(code);
        thread.start();
        thread.join();
    }

    @Test
    @DisplayName("it guards from the first acquire to the last release")
    void acquiredTwice() {
        SynchronizerLocks.tried(mutex, true);
        SynchronizerLocks.tried(mutex, true);
        assertTrue(guarded());
        assertFalse(HeldLocks.anyHeld(), "only the lockset counts it");
        release(mutex, false);
        assertTrue(guarded(), "one acquire is left");
        release(mutex, true);
        assertFalse(guarded());
    }

    @Test
    @DisplayName("each thread that has it holds the same lock")
    void oneAfterTheOther() throws InterruptedException {
        SynchronizerLocks.tried(mutex, true);
        long mine = HeldLocks.lockFingerprint(true);
        release(mutex, true);
        long[] theirs = new long[1];
        onAnotherThread(() -> {
            SynchronizerLocks.tried(mutex, true);
            theirs[0] = HeldLocks.lockFingerprint(true);
        });
        assertEquals(mine, theirs[0]);
    }

    @Test
    @DisplayName("two threads in it at once end that for good")
    void twoAtOnce() throws InterruptedException {
        SynchronizerLocks.tried(mutex, true);
        boolean[] second = new boolean[1];
        onAnotherThread(() -> {
            SynchronizerLocks.tried(mutex, true);
            second[0] = guarded();
            release(mutex, true);
        });
        assertFalse(second[0], "the second");
        assertFalse(guarded(), "nor the first");
        release(mutex, true);
        SynchronizerLocks.tried(mutex, true);
        assertFalse(guarded(), "nor anyone after them");
    }

    @Test
    @DisplayName("its own monitor is another lock: the two keep nobody out of each other")
    void notItsMonitor() {
        SynchronizerLocks.tried(mutex, true);
        long acquired = HeldLocks.lockFingerprint(true);
        release(mutex, true);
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
        SynchronizerLocks.tried(one, true);
        long first = HeldLocks.lockFingerprint(true);
        release(one, true);
        SynchronizerLocks.tried(other, true);
        assertNotEquals(first, HeldLocks.lockFingerprint(true));
        release(other, true);
        assertDoesNotThrow(() -> SynchronizerLocks.tried(new Object() {
            @Override
            public int hashCode() {
                throw new IllegalStateException("not to be asked");
            }
        }, true));
    }

    @Test
    @DisplayName("a refusal changes nothing")
    void refused() throws InterruptedException {
        SynchronizerLocks.tried(mutex, true);
        onAnotherThread(() -> SynchronizerLocks.tried(mutex, false));
        assertTrue(guarded());
        release(mutex, true);
        SynchronizerLocks.tried(mutex, false);
        assertFalse(guarded());
    }

    @Test
    @DisplayName("the next thread may be in before the release of the last one returns")
    void handedOver() throws InterruptedException {
        SynchronizerLocks.tried(mutex, true);
        SynchronizerLocks.releasing(mutex);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch returned = new CountDownLatch(1);
        boolean[] next = new boolean[2];
        Thread thread = new Thread(() -> {
            SynchronizerLocks.tried(mutex, true);
            next[0] = guarded();
            entered.countDown();
            try {
                returned.await();
            } catch (InterruptedException e) {
                return;
            }
            next[1] = guarded();
            release(mutex, true);
        });
        thread.start();
        entered.await();
        assertFalse(guarded(), "the next has it");
        SynchronizerLocks.released(mutex, true);
        returned.countDown();
        thread.join();
        assertTrue(next[0], "before");
        assertTrue(next[1], "after");
        SynchronizerLocks.tried(mutex, true);
        assertTrue(guarded());
    }

    @Test
    @DisplayName("what the holder does once it may have let go is not guarded")
    void inTheRelease() {
        SynchronizerLocks.tried(mutex, true);
        SynchronizerLocks.releasing(mutex);
        assertFalse(guarded(), "the state may say free already");
        SynchronizerLocks.released(mutex, false);
        assertTrue(guarded(), "one hold is left");
    }

    @Test
    @DisplayName("a release that calls another and a hold nobody saw contradict nothing")
    void releasedTwice() throws InterruptedException {
        SynchronizerLocks.tried(mutex, true);
        SynchronizerLocks.releasing(mutex);
        SynchronizerLocks.releasing(mutex);
        SynchronizerLocks.released(mutex, true);
        onAnotherThread(() -> SynchronizerLocks.tried(mutex, true));
        SynchronizerLocks.released(mutex, true);

        Object other = new Object();
        SynchronizerLocks.tried(other, true);
        release(other, true);
        SynchronizerLocks.releasing(other); // taken in a way that was not seen
        boolean[] next = new boolean[1];
        onAnotherThread(() -> {
            SynchronizerLocks.tried(other, true);
            SynchronizerLocks.releasing(other);
        });
        SynchronizerLocks.released(other, true);
        onAnotherThread(() -> {
            SynchronizerLocks.tried(other, true);
            next[0] = guarded();
        });
        assertTrue(next[0], "still a lock");
    }

    @Test
    @DisplayName("a release that leaves one hold lets nobody else in")
    void keptByARelease() throws InterruptedException {
        SynchronizerLocks.tried(mutex, true);
        release(mutex, false);
        onAnotherThread(() -> {
            SynchronizerLocks.tried(mutex, true);
            release(mutex, true);
        });
        assertFalse(guarded(), "two at once");
        SynchronizerLocks.tried(mutex, true);
        assertFalse(guarded(), "and so no lock");
    }

    @Test
    @DisplayName("one never released guards nothing once it is gone, or once another run starts")
    void neverReleased() throws InterruptedException {
        Object gate = new Object();
        WeakReference<Object> gone = new WeakReference<>(gate);
        SynchronizerLocks.tried(gate, true);
        assertTrue(guarded());
        gate = null;
        for (int i = 0; i < 100 && gone.get() != null; i++) {
            System.gc();
            Thread.sleep(10);
        }
        assertEquals(null, gone.get(), "collected");
        assertFalse(guarded());

        SynchronizerLocks.tried(mutex, true);
        SynchronizerLocks.clear();
        assertFalse(guarded());
        SynchronizerLocks.tried(mutex, true);
        assertTrue(guarded(), "the new run follows it anew");
    }

    @Test
    @DisplayName("a release by another thread ends it too, and one by nobody's holder changes nothing")
    void releasedByAnother() throws InterruptedException {
        release(mutex, true);
        SynchronizerLocks.tried(mutex, true);
        assertTrue(guarded());
        onAnotherThread(() -> release(mutex, true));
        assertFalse(guarded());
    }
}
