package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which boolean flags count as a lock between the store that takes them and the one that gives them back (#2270). */
class FlagLocksTest {

    private static final String BUSY = "Slot.busy";

    private final Object slot = new Object();
    private final Object pool = new Object();

    @AfterEach
    void forget() {
        HeldLocks.clear();
        FlagLocks.clear();
    }

    /** A store of {@code value}, by a method that read the flag before it or not, under {@code monitor}. */
    private void store(Object monitor, boolean value, boolean checked) {
        try (HeldLocks.Guard held = HeldLocks.holding(monitor)) {
            FlagLocks.storing(slot, value, BUSY, checked);
        }
    }

    private void take() {
        store(pool, true, true);
    }

    private void giveBack() {
        store(pool, false, false);
    }

    private static boolean guarded() {
        return HeldLocks.lockFingerprint(true) != 0L;
    }

    private static <T> T onAnotherThread(java.util.function.Supplier<T> code) throws InterruptedException {
        AtomicReference<T> result = new AtomicReference<>();
        Thread thread = new Thread(() -> result.set(code.get()));
        thread.start();
        thread.join();
        return result.get();
    }

    @Test
    @DisplayName("between the two stores the flag guards, and each holder has the same lock")
    void theHolderIsGuarded() throws InterruptedException {
        assertFalse(guarded());
        take();
        long mine = HeldLocks.lockFingerprint(true);
        assertTrue(mine != 0L, "taken");
        assertEquals(0L, onAnotherThread(() -> HeldLocks.lockFingerprint(true)), "by this thread only");
        giveBack();
        assertFalse(guarded(), "given back");
        assertEquals(mine, onAnotherThread(() -> {
            take();
            long theirs = HeldLocks.lockFingerprint(true);
            giveBack();
            return theirs;
        }));
    }

    @Test
    @DisplayName("a flag that is true when free counts as well")
    void theOtherWayRound() {
        store(pool, false, true);
        assertTrue(guarded());
        store(pool, true, false);
        assertFalse(guarded());
    }

    @Test
    @DisplayName("a store by a method that never looked at the flag takes nothing")
    void anUncheckedStoreTakesNothing() {
        store(pool, true, false);
        assertFalse(guarded());
    }

    @Test
    @DisplayName("a store that takes a flag which is taken already shows that it excludes nobody")
    void takenTwice() throws InterruptedException {
        take();
        assertFalse(onAnotherThread(() -> {
            take();
            return guarded();
        }), "the second");
        assertFalse(guarded(), "nor the first any more");
        giveBack();
        take();
        assertFalse(guarded(), "for the rest of the run");
    }

    @Test
    @DisplayName("a flag taken with no look at it, while others look, excludes nobody")
    void takenWithoutALook() {
        take();
        giveBack();
        store(pool, true, false);
        assertFalse(guarded());
        store(pool, false, false);
        take();
        assertFalse(guarded());
    }

    @Test
    @DisplayName("a flag another thread clears is a signal, not a lock")
    void clearedByAnother() throws InterruptedException {
        take();
        onAnotherThread(() -> {
            giveBack();
            return null;
        });
        assertFalse(guarded());
        take();
        assertFalse(guarded());
    }

    @Test
    @DisplayName("clearing a flag that is clear changes nothing")
    void clearedTwice() throws InterruptedException {
        take();
        giveBack();
        onAnotherThread(() -> {
            giveBack();
            return null;
        });
        take();
        assertTrue(guarded());
    }

    @Test
    @DisplayName("stores with no lock in common make no lock")
    void storesUnderDifferentLocks() {
        take();
        giveBack();
        store(new Object(), true, true);
        assertFalse(guarded(), "taken under another lock");
        FlagLocks.clear();
        FlagLocks.storing(slot, true, BUSY, true);
        assertFalse(guarded(), "taken under none");
        FlagLocks.clear();
        take();
        FlagLocks.storing(slot, false, BUSY, false);
        take();
        assertFalse(guarded(), "given back under none");
    }

    @Test
    @DisplayName("the flag of one object does not guard what the flag of another does")
    void twoObjects() {
        take();
        long first = HeldLocks.lockFingerprint(true);
        giveBack();
        try (HeldLocks.Guard held = HeldLocks.holding(pool)) {
            FlagLocks.storing(new Object(), true, BUSY, true);
        }
        assertTrue(guarded());
        assertFalse(first == HeldLocks.lockFingerprint(true));
    }

    /** A store of {@code holder} in the slot's owner field (#2273). */
    private void own(Thread holder, boolean checked) {
        try (HeldLocks.Guard held = HeldLocks.holding(pool)) {
            FlagLocks.owning(slot, holder, "Slot.owner", checked);
        }
    }

    @Test
    @DisplayName("a thread that stores itself as the owner has the object until it stores null, twice in or not")
    void anOwner() throws InterruptedException {
        own(Thread.currentThread(), true);
        assertTrue(guarded());
        own(Thread.currentThread(), true);
        assertTrue(guarded(), "it was the owner already");
        assertEquals(0L, onAnotherThread(() -> HeldLocks.lockFingerprint(true)), "by this thread only");
        own(null, false);
        assertFalse(guarded(), "given back");
        own(Thread.currentThread(), true);
        assertTrue(guarded(), "and taken again");
    }

    @Test
    @DisplayName("an owner field that is overwritten, or handed to another thread, is no lock")
    void anOwnerThatIsNone() throws InterruptedException {
        own(Thread.currentThread(), true);
        onAnotherThread(() -> {
            own(Thread.currentThread(), false);
            return null;
        });
        assertFalse(guarded(), "somebody else came in");

        FlagLocks.clear();
        own(Thread.currentThread(), true);
        own(new Thread(() -> { }), true);
        assertFalse(guarded(), "handed on while in use");

        FlagLocks.clear();
        own(new Thread(() -> { }), true);
        assertFalse(guarded(), "never this thread's");
    }

    @Test
    @DisplayName("a flag that no object ever gives back marks something done, and is no lock")
    void aFlagSetOnce() {
        Object[] all = new Object[40];
        for (int i = 0; i < all.length; i++) {
            all[i] = new Object();
            try (HeldLocks.Guard held = HeldLocks.holding(pool)) {
                FlagLocks.storing(all[i], true, "Task.started", true);
            }
        }
        assertFalse(guarded(), "none of the forty, or a thread would carry them all");
    }

    @Test
    @DisplayName("a flag still taken when a run starts is no lock any more")
    void takenWhenARunStarts() {
        take();
        FlagLocks.clear();
        assertFalse(guarded(), "its give-back would find nothing to end");
        giveBack();
        assertFalse(guarded());
        take();
        assertTrue(guarded(), "the new run follows it anew");
    }

    @Test
    @DisplayName("a flag of an object nobody has any more is dropped")
    void theObjectIsGone() throws InterruptedException {
        take();
        giveBack();
        Object item = new Object();
        java.lang.ref.WeakReference<Object> gone = new java.lang.ref.WeakReference<>(item);
        try (HeldLocks.Guard held = HeldLocks.holding(pool)) {
            FlagLocks.storing(item, true, BUSY, true);
        }
        assertTrue(guarded());
        item = null;
        for (int i = 0; i < 100 && gone.get() != null; i++) {
            System.gc();
            Thread.sleep(10);
        }
        assertEquals(null, gone.get(), "collected");
        assertFalse(guarded());
    }

    @Test
    @DisplayName("only the lockset counts it: a sleep while a flag is set holds up nobody's monitor")
    void itIsNoMonitor() {
        take();
        assertFalse(HeldLocks.anyHeld());
    }
}
