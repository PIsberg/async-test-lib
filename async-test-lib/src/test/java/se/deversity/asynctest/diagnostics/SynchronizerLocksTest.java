package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
        SynchronizerLocks.acquired(mutex);
        SynchronizerLocks.acquired(mutex);
        assertTrue(guarded());
        assertFalse(HeldLocks.anyHeld(), "only the lockset counts it");
        SynchronizerLocks.releasing(mutex);
        assertTrue(guarded(), "one acquire is left");
        SynchronizerLocks.releasing(mutex);
        assertFalse(guarded());
    }

    @Test
    @DisplayName("each thread that has it holds the same lock")
    void oneAfterTheOther() throws InterruptedException {
        SynchronizerLocks.acquired(mutex);
        long mine = HeldLocks.lockFingerprint(true);
        SynchronizerLocks.releasing(mutex);
        long[] theirs = new long[1];
        onAnotherThread(() -> {
            SynchronizerLocks.acquired(mutex);
            theirs[0] = HeldLocks.lockFingerprint(true);
        });
        assertEquals(mine, theirs[0]);
    }

    @Test
    @DisplayName("two threads in it at once end that for good")
    void twoAtOnce() throws InterruptedException {
        SynchronizerLocks.acquired(mutex);
        boolean[] second = new boolean[1];
        onAnotherThread(() -> {
            SynchronizerLocks.acquired(mutex);
            second[0] = guarded();
            SynchronizerLocks.releasing(mutex);
        });
        assertFalse(second[0], "the second");
        assertFalse(guarded(), "nor the first");
        SynchronizerLocks.releasing(mutex);
        SynchronizerLocks.acquired(mutex);
        assertFalse(guarded(), "nor anyone after them");
    }

    @Test
    @DisplayName("a release by another thread ends it too, and one by nobody's holder changes nothing")
    void releasedByAnother() throws InterruptedException {
        SynchronizerLocks.releasing(mutex);
        SynchronizerLocks.acquired(mutex);
        assertTrue(guarded());
        onAnotherThread(() -> SynchronizerLocks.releasing(mutex));
        assertFalse(guarded());
    }
}
