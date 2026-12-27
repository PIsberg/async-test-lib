package se.deversity.asynctest.telemetry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.HeldLocks;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import java.util.function.Supplier;
import java.util.stream.Stream;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("SpinLocks: compare-and-swap spinlock lifecycle and reconfirmation (#621)")
class SpinLocksTest {

    private static final VarHandle INT_HANDLE;

    static {
        try {
            INT_HANDLE = MethodHandles.lookup().findVarHandle(HolderBean.class, "busy", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    static final class HolderBean {
        volatile int busy;
    }

    static class ResolveBase {
        volatile int state;
    }

    static final class ResolveSub extends ResolveBase {
        volatile int busy;
    }

    private static final String SUB_BUSY = ResolveSub.class.getName() + ".busy";
    private static final String BASE_STATE = ResolveBase.class.getName() + ".state";

    private static AtomicIntegerFieldUpdater<ResolveBase> baseStateUpdater() {
        return AtomicIntegerFieldUpdater.newUpdater(ResolveBase.class, "state");
    }

    @BeforeEach
    @AfterEach
    void resetSpinLocks() {
        SpinLocks.resetForTesting();
        HeldLocks.clear();
    }

    @Test
    @DisplayName("a flag each object swaps from 0 to 1 once and never back is not a held lock (#2056)")
    void aFlagSwappedOnceAndNeverReleasedIsNotAHeldLock() {
        // Armeria's subscribed and initializationTriggered flags: one compare-and-set per object,
        // never set back. Taken for spinlocks, they piled up on an event loop's lockset, 41 deep.
        for (int i = 0; i < 200; i++) {
            assertTrue(TelemetryRegistry.compareAndSetInt(INT_HANDLE, new HolderBean(), 0, 1));
        }
        assertFalse(HeldLocks.anyHeld(),
                "200 one-shot flags, none ever released, must not stay in the lockset");

        HolderBean last = new HolderBean();
        assertTrue(TelemetryRegistry.compareAndSetInt(INT_HANDLE, last, 0, 1));
        SpinLocks.Lock lock = SpinLocks.lockFor(last, SpinLocks.fieldOf(INT_HANDLE));
        assertFalse(lock != null && HeldLocks.holds(lock),
                "once the field is known never to be released, a new swap declares nothing");
    }

    @Test
    @DisplayName("atomics won once and never set back do not crowd a real lock out of the lockset (#2063)")
    void oneShotAtomicFlagsDoNotCrowdOutARealLock() {
        // closed.compareAndSet(false, true) on 200 objects: each atomic is keyed alone, so no
        // per-field count can call them flags, and each stayed held by the thread that won it.
        for (int i = 0; i < 200; i++) {
            assertTrue(TelemetryRegistry.compareAndSetAtomicBoolean(new AtomicBoolean(), false, true));
        }
        Object monitor = new Object();
        HeldLocks.acquired(monitor);
        try {
            assertTrue(HeldLocks.holds(monitor),
                    "a lock taken after 200 one-shot atomic flags must still be recorded");
        } finally {
            HeldLocks.released(monitor);
        }
    }

    @Test
    @DisplayName("atomic spinlocks held together within the bound all stay held (#2063)")
    void nestedAtomicSpinlocksStayHeld() {
        AtomicBoolean[] held = new AtomicBoolean[SpinLocks.MAX_ATOMIC_HOLDS];
        for (int i = 0; i < held.length; i++) {
            held[i] = new AtomicBoolean();
            assertTrue(TelemetryRegistry.compareAndSetAtomicBoolean(held[i], false, true));
        }
        for (AtomicBoolean flag : held) {
            SpinLocks.Lock lock = SpinLocks.lockFor(flag);
            assertTrue(lock != null && HeldLocks.holds(lock),
                    "every atomic spinlock still held within the bound stays in the lockset");
        }
        AtomicBoolean newest = new AtomicBoolean();
        assertTrue(TelemetryRegistry.compareAndSetAtomicBoolean(newest, false, true));
        SpinLocks.Lock newestLock = SpinLocks.lockFor(newest);
        SpinLocks.Lock oldestLock = SpinLocks.lockFor(held[0]);
        assertTrue(newestLock != null && HeldLocks.holds(newestLock), "the newest hold is declared");
        assertFalse(oldestLock != null && HeldLocks.holds(oldestLock),
                "past the bound the oldest hold is taken for a one-shot flag and leaves the set");
        for (AtomicBoolean flag : held) {
            TelemetryRegistry.setAtomicBoolean(flag, false);
        }
        TelemetryRegistry.setAtomicBoolean(newest, false);
    }

    @Test
    @DisplayName("a holder whose lock others count on, a futex that says somebody waits, comes after those that held it before (#2290)")
    void aHolderWhoseLockIsCountedOnComesAfterTheEarlierHolders() {
        AtomicInteger atomic = new AtomicInteger();
        assertOrderedOnceCountedOn("an AtomicInteger", () -> TelemetryRegistry.compareAndSetAtomicInteger(atomic, 0, 1),
                () -> TelemetryRegistry.setAtomicInteger(atomic, 0), () -> TelemetryRegistry.compareAndSetAtomicInteger(atomic, 1, 2));
        HolderBean bean = new HolderBean();
        assertOrderedOnceCountedOn("a VarHandle", () -> TelemetryRegistry.compareAndSetInt(INT_HANDLE, bean, 0, 1),
                () -> TelemetryRegistry.setReleaseInt(INT_HANDLE, bean, 0), () -> TelemetryRegistry.compareAndSetInt(INT_HANDLE, bean, 1, 2));
    }

    private static void assertOrderedOnceCountedOn(String lock, BooleanSupplier take, Runnable letGo, BooleanSupplier countOn) {
        AtomicReference<HappensBefore.Stamp> earlier = new AtomicReference<>();
        onThread(() -> {
            assertTrue(take.getAsBoolean(), lock);
            earlier.set(HappensBefore.current());
            letGo.run();
        });
        List<Boolean> ordered = new ArrayList<>();
        List<Boolean> held = new ArrayList<>();
        Runnable look = () -> {
            held.add(HeldLocks.anyHeld()); // as the recording of an access does before it takes the stamp
            HappensBefore.Stamp now = HappensBefore.current();
            ordered.add(HappensBefore.merged(now, earlier.get()) == now);
        };
        onThread(() -> {
            assertTrue(take.getAsBoolean(), lock);
            look.run();
            onThread(() -> assertTrue(countOn.getAsBoolean(), lock));
            look.run();
        });

        assertEquals(List.of(true, false), held, lock + ": the lockset knows a lock by its 1");
        assertEquals(List.of(false, true), ordered, lock + ": the lockset judges until then, and the order from then on");
    }

    @Test
    @DisplayName("a holder that is counted on while it is about to let go comes after those that held it before (#2290)")
    void aHolderThatIsCountedOnAsItLetsGo() {
        AtomicInteger wip = new AtomicInteger();
        AtomicReference<HappensBefore.Stamp> earlier = new AtomicReference<>();
        onThread(() -> {
            assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(wip, 0, 1));
            earlier.set(HappensBefore.current());
            assertEquals(0, TelemetryRegistry.decrementAndGetAtomicInteger(wip));
        });
        onThread(() -> {
            assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(wip, 0, 1));
            PublishingUpdates.setTestHookBeforeSwap(() -> {
                PublishingUpdates.setTestHookBeforeSwap(null);
                for (int i = 0; i < 6; i++) {
                    onThread(() -> TelemetryRegistry.getAndIncrementAtomicInteger(wip));
                }
            });
            try {
                assertEquals(6, TelemetryRegistry.decrementAndGetAtomicInteger(wip), "it was about to store the 0");
            } finally {
                PublishingUpdates.setTestHookBeforeSwap(null);
            }
            HeldLocks.anyHeld();
            HappensBefore.Stamp now = HappensBefore.current();
            assertEquals(now, HappensBefore.merged(now, earlier.get()));
        });
    }

    @Test
    @DisplayName("whoever takes a lock that another thread has just swapped back to 0 comes after that one, though it has yet to say so")
    void aLockHandedOverByASwapThatIsUnderWay() throws Exception {
        AtomicInteger lock = new AtomicInteger();
        CountDownLatch swapped = new CountDownLatch(1);
        CountDownLatch taken = new CountDownLatch(1);
        AtomicReference<HappensBefore.Stamp> handedOver = new AtomicReference<>();
        assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(lock, 0, 1));
        Thread other = new Thread(() -> {
            handedOver.set(HappensBefore.current());
            NumberSwaps.swapValue(NumberSwaps.NumberIn.COUNTER, lock, TelemetryRegistry.SLOT_VALUE, 1, 0, true, lock::get, () -> {
                boolean won = lock.compareAndSet(1, 0);
                swapped.countDown();
                try {
                    assertTrue(taken.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return won;
            });
        });
        other.start();
        assertTrue(swapped.await(10, TimeUnit.SECONDS));
        assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(lock, 0, 1));
        HappensBefore.Stamp now = HappensBefore.current();
        taken.countDown();
        other.join();

        assertEquals(now, HappensBefore.merged(now, handedOver.get()), "it did not take the lock and yet let go of it");
    }

    @Test
    @DisplayName("a thread whose 1 another one swaps for a 0 before it has noted that it put it there comes after whoever puts the next one there")
    void aTokenTakenAsSoonAsItIsThere() {
        AtomicInteger token = new AtomicInteger();
        assertTrue(NumberSwaps.swapOrLock(NumberSwaps.NumberIn.COUNTER, token, TelemetryRegistry.SLOT_VALUE, 0, 1, token::get, () -> {
            boolean won = token.compareAndSet(0, 1);
            onThread(() -> assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(token, 1, 0)));
            return won;
        }));
        AtomicReference<HappensBefore.Stamp> giver = new AtomicReference<>();
        onThread(() -> {
            giver.set(HappensBefore.current());
            TelemetryRegistry.setAtomicInteger(token, 1);
        });
        assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(token, 1, 0));
        HappensBefore.Stamp now = HappensBefore.current();

        assertEquals(now, HappensBefore.merged(now, giver.get()), "the 1 it took was not its own");
    }

    @Test
    @DisplayName("a holder whose 1 another thread takes and puts back while it is about to swap it comes after that one")
    void aTokenTakenAndPutBackMeanwhile() {
        List<Consumer<AtomicInteger>> givings = List.of(token -> TelemetryRegistry.setAtomicInteger(token, 1),
                token -> assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(token, 0, 1)));
        for (Consumer<AtomicInteger> giving : givings) {
            AtomicInteger token = new AtomicInteger();
            AtomicReference<HappensBefore.Stamp> other = new AtomicReference<>();
            assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(token, 0, 1));
            assertTrue(NumberSwaps.swapValue(NumberSwaps.NumberIn.COUNTER, token, TelemetryRegistry.SLOT_VALUE, 1, 0, true, token::get, () -> {
                onThread(() -> {
                    assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(token, 1, 0));
                    other.set(HappensBefore.current());
                    giving.accept(token);
                });
                return token.compareAndSet(1, 0);
            }));
            assertTrue(isAfter(other.get()), "giving " + givings.indexOf(giving) + ": the 1 it took was put there by the other");
        }
    }

    @Test
    @DisplayName("a try for a lock whose holder is about to store the 0 comes after what that one did before it took it, as one that finds it held")
    void aTryWhileTheHolderLetsGo() {
        AtomicInteger number = new AtomicInteger();
        AtomicBoolean flag = new AtomicBoolean();
        Map<Object, Runnable> takings = new LinkedHashMap<>();
        takings.put(number, () -> assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(number, 0, 1)));
        takings.put(flag, () -> assertTrue(TelemetryRegistry.compareAndSetAtomicBoolean(flag, false, true)));
        for (Map.Entry<Object, Runnable> taking : takings.entrySet()) {
            Object lock = taking.getKey();
            AtomicReference<HappensBefore.Stamp> before = new AtomicReference<>();
            AtomicReference<HappensBefore.Stamp> holder = new AtomicReference<>();
            onThread(() -> {
                before.set(HappensBefore.current());
                taking.getValue().run();
                holder.set(HappensBefore.current());
                HappensBefore.releaseVolatile(lock, TelemetryRegistry.SLOT_VALUE, 0L); // and the 1 is there still
            });
            onThread(() -> {
                assertFalse(lock == flag ? TelemetryRegistry.compareAndSetAtomicBoolean(flag, false, true)
                        : TelemetryRegistry.compareAndSetAtomicInteger(number, 0, 1));
                assertTrue(isAfter(before.get()), lock.getClass() + ": it goes on without the lock (#2292)");
                assertFalse(isAfter(holder.get()), lock.getClass() + ": the holder has not let go of it");
            });
        }

        AtomicReference<HappensBefore.Stamp> closer = new AtomicReference<>();
        onThread(() -> {
            closer.set(HappensBefore.current());
            TelemetryRegistry.setAtomicInteger(number, 1);
        });
        onThread(() -> {
            assertFalse(TelemetryRegistry.compareAndSetAtomicInteger(number, 0, 1));
            assertTrue(isAfter(closer.get()), "that 1 is nobody's lock");
        });
    }

    @Test
    @DisplayName("a holder that stalls between the swap that lets go of a lock and its release takes nothing from the next one")
    void aHolderThatStallsAsItLetsGo() throws Exception {
        ExecutorService next = Executors.newSingleThreadExecutor();
        try {
            AtomicInteger lock = new AtomicInteger();
            AtomicReference<HappensBefore.Stamp> second = new AtomicReference<>();
            assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(lock, 0, 1));
            HappensBefore.Stamp first = HappensBefore.current();
            assertTrue(NumberSwaps.swapValue(NumberSwaps.NumberIn.COUNTER, lock, TelemetryRegistry.SLOT_VALUE, 1, 0, true, lock::get, () -> {
                boolean won = lock.compareAndSet(1, 0);
                finish(next.submit(() -> {
                    second.set(HappensBefore.current());
                    assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(lock, 0, 1)); // waits for a while, not for ever
                    assertFalse(isAfter(first), "the next holder after the first");
                }));
                return won;
            }));
            assertFalse(isAfter(second.get()), "the first holder after the next");
            finish(next.submit(() -> assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(lock, 1, 0))));
            onThread(() -> {
                assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(lock, 0, 1));
                assertFalse(isAfter(first), "a third one after the first");
                assertFalse(isAfter(second.get()), "a third one after the next");
            });
        } finally {
            next.shutdownNow();
        }
    }

    @Test
    @DisplayName("a swap whose thread stalls before its release comes after nobody who has stored what it expected since")
    void aSwapThatIsUndoneWhileItsThreadStalls() {
        AtomicInteger number = new AtomicInteger(3);
        AtomicReference<HappensBefore.Stamp> undoing = new AtomicReference<>();
        assertTrue(NumberSwaps.swapValue(NumberSwaps.NumberIn.COUNTER, number, TelemetryRegistry.SLOT_VALUE, 3, 4, true, number::get, () -> {
            boolean won = number.compareAndSet(3, 4);
            onThread(() -> {
                undoing.set(HappensBefore.current());
                assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(number, 4, 3));
            });
            return won;
        }));
        assertFalse(isAfter(undoing.get()), "a number");

        AtomicReference<Object> slot = new AtomicReference<>("off");
        assertTrue(ReferenceSwaps.swapReference(ReferenceSwaps.ReferenceIn.ATOMIC, slot, null, 0, TelemetryRegistry.SLOT_VALUE, null,
                "off", "on", true, (holder, selector, index) -> slot.get(), (holder, selector, index, expected, update) -> {
                    boolean won = slot.compareAndSet(expected, update);
                    onThread(() -> {
                        undoing.set(HappensBefore.current());
                        assertTrue(TelemetryRegistry.compareAndSetAtomicReference(slot, "on", "off"));
                    });
                    return won;
                }));
        assertFalse(isAfter(undoing.get()), "a reference");
    }

    @Test
    @DisplayName("a holder whose lock was counted on in attempts that lost comes after whoever published the 0")
    void aZeroThatManyAttemptsPushedOut() {
        AtomicInteger busy = new AtomicInteger();
        AtomicReference<HappensBefore.Stamp> earlier = new AtomicReference<>();
        onThread(() -> {
            earlier.set(HappensBefore.current());
            TelemetryRegistry.setAtomicInteger(busy, 5);
            assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(busy, 5, 0));
            assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(busy, 0, 1));
            TelemetryRegistry.setAtomicInteger(busy, 0);
        });
        onThread(() -> {
            for (int i = 0; i < 8; i++) { // more than a number keeps
                HappensBefore.releaseVolatile(busy, TelemetryRegistry.SLOT_VALUE, 7L);
            }
        });
        assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(busy, 0, 1));
        assertTrue(isAfter(earlier.get()));
    }

    /** {@return whether the calling thread comes after what the thread of {@code other} had done by that} */
    private static boolean isAfter(HappensBefore.Stamp other) {
        HappensBefore.Stamp now = HappensBefore.current();
        return now.equals(HappensBefore.merged(now, other));
    }

    private static void finish(Future<?> work) {
        try {
            work.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void onThread(Runnable work) {
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread thread = new Thread(work);
        thread.setUncaughtExceptionHandler((dead, why) -> thrown.set(why));
        thread.start();
        try {
            thread.join();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        assertNull(thrown.get());
    }

    @Test
    @DisplayName("a spinlock seen released once stays a lock however many holds follow (#2056)")
    void aSpinlockSeenReleasedStaysALock() {
        HolderBean first = new HolderBean();
        assertTrue(TelemetryRegistry.compareAndSetInt(INT_HANDLE, first, 0, 1));
        TelemetryRegistry.setInt(INT_HANDLE, first, 0);
        // Then many holds of other objects of the class, each still running when the next starts.
        HolderBean[] held = new HolderBean[40];
        for (int i = 0; i < held.length; i++) {
            held[i] = new HolderBean();
            assertTrue(TelemetryRegistry.compareAndSetInt(INT_HANDLE, held[i], 0, 1));
        }
        SpinLocks.Lock lock = SpinLocks.lockFor(held[held.length - 1], SpinLocks.fieldOf(INT_HANDLE));
        assertTrue(lock != null && HeldLocks.holds(lock),
                "a field released once is a spinlock: its newest hold is still declared");
    }

    @Test
    @DisplayName("stale holder is revoked when another thread swaps before writing holder (#621)")
    void staleHolderIsRevokedWhenAnotherThreadSwapsBeforeWritingHolder() throws Exception {
        AtomicBoolean flag = new AtomicBoolean();
        assertTrue(TelemetryRegistry.compareAndSetAtomicBoolean(flag, false, true));
        SpinLocks.Lock lock = SpinLocks.lockFor(flag);
        assertTrue(lock != null && HeldLocks.holds(lock), "Thread A holds lock after acquire");

        // Thread A releases unobserved (weaver not notified, flag becomes false).
        flag.set(false);

        CountDownLatch swapDone = new CountDownLatch(1);
        CountDownLatch verifyDone = new CountDownLatch(1);
        SpinLocks.setTestHookAfterSwap(() -> {
            swapDone.countDown();
            try {
                assertTrue(verifyDone.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        Thread threadB = new Thread(() -> {
            assertTrue(TelemetryRegistry.compareAndSetAtomicBoolean(flag, false, true));
        });
        threadB.start();

        assertTrue(swapDone.await(5, TimeUnit.SECONDS));
        // At this point, Thread B has completed the swap (flag is true), but has not run wonBy yet.
        assertTrue(flag.get(), "flag is locked by Thread B");
        assertFalse(HeldLocks.holds(lock),
                "Thread A must be revoked: B won the swap even before writing itself as holder (#621)");
        assertFalse(lock.stillHeld(), "stillHeld() must return false on thread A");

        verifyDone.countDown();
        threadB.join();
    }

    @Test
    @DisplayName("VarHandle stale holder is revoked when another thread swaps (#621)")
    void varHandleStaleHolderIsRevokedWhenAnotherThreadSwaps() throws Exception {
        HolderBean bean = new HolderBean();
        assertTrue(TelemetryRegistry.compareAndSetInt(INT_HANDLE, bean, 0, 1));
        String field = SpinLocks.fieldOf(INT_HANDLE);
        SpinLocks.Lock lock = SpinLocks.lockFor(bean, field);
        assertTrue(lock != null && HeldLocks.holds(lock), "Thread A holds lock after acquire");

        // Thread A releases unobserved.
        bean.busy = 0;

        CountDownLatch swapDone = new CountDownLatch(1);
        CountDownLatch verifyDone = new CountDownLatch(1);
        SpinLocks.setTestHookAfterSwap(() -> {
            swapDone.countDown();
            try {
                assertTrue(verifyDone.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        Thread threadB = new Thread(() -> {
            assertTrue(TelemetryRegistry.compareAndSetInt(INT_HANDLE, bean, 0, 1));
        });
        threadB.start();

        assertTrue(swapDone.await(5, TimeUnit.SECONDS));
        assertTrue(bean.busy == 1, "busy flag was swapped to 1 by Thread B");
        assertFalse(HeldLocks.holds(lock),
                "Thread A must be revoked: B won the swap even before writing itself as holder (#621)");
        assertFalse(lock.stillHeld(), "stillHeld() must return false on thread A");

        verifyDone.countDown();
        threadB.join();
    }

    @Test
    @DisplayName("AtomicIntegerFieldUpdater stale holder is revoked when another thread swaps (#621)")
    void updaterStaleHolderIsRevokedWhenAnotherThreadSwaps() throws Exception {
        AtomicIntegerFieldUpdater<HolderBean> updater =
                AtomicIntegerFieldUpdater.newUpdater(HolderBean.class, "busy");
        TelemetryRegistry.atomicUpdaterBound(updater, "HolderBean.busy");
        HolderBean bean = new HolderBean();
        assertTrue(TelemetryRegistry.compareAndSetIntUpdater(updater, bean, 0, 1));
        SpinLocks.Lock lock = SpinLocks.lockFor(bean, "HolderBean.busy");
        assertTrue(lock != null && HeldLocks.holds(lock), "Thread A holds lock after acquire");

        // Thread A releases unobserved.
        bean.busy = 0;

        CountDownLatch swapDone = new CountDownLatch(1);
        CountDownLatch verifyDone = new CountDownLatch(1);
        SpinLocks.setTestHookAfterSwap(() -> {
            swapDone.countDown();
            try {
                assertTrue(verifyDone.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        Thread threadB = new Thread(() -> {
            assertTrue(TelemetryRegistry.compareAndSetIntUpdater(updater, bean, 0, 1));
        });
        threadB.start();

        assertTrue(swapDone.await(5, TimeUnit.SECONDS));
        assertTrue(bean.busy == 1, "busy flag was swapped to 1 by Thread B");
        assertFalse(HeldLocks.holds(lock),
                "Thread A must be revoked: B won the swap even before writing itself as holder (#621)");
        assertFalse(lock.stillHeld(), "stillHeld() must return false on thread A");

        verifyDone.countDown();
        threadB.join();
    }

    @Test
    @DisplayName("active holder is not revoked by failed swap attempt from another thread (#621)")
    void activeHolderIsNotRevokedByFailedSwapAttemptFromAnotherThread() throws Exception {
        AtomicBoolean flag = new AtomicBoolean();
        assertTrue(TelemetryRegistry.compareAndSetAtomicBoolean(flag, false, true));
        SpinLocks.Lock lock = SpinLocks.lockFor(flag);
        assertTrue(lock != null && HeldLocks.holds(lock), "Thread A holds lock");

        Thread threadB = new Thread(() -> {
            assertFalse(TelemetryRegistry.compareAndSetAtomicBoolean(flag, false, true),
                    "CAS must fail because flag is already held");
        });
        threadB.start();
        threadB.join();

        assertTrue(HeldLocks.holds(lock), "Thread A's hold must remain valid after failed CAS attempt");
        assertTrue(lock.stillHeld(), "stillHeld() must return true for active holder");
    }

    @Test
    @DisplayName("AtomicInteger stale holder is revoked when another thread swaps (#621)")
    void atomicIntegerStaleHolderIsRevokedWhenAnotherThreadSwaps() throws Exception {
        AtomicInteger count = new AtomicInteger();
        assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(count, 0, 1));
        SpinLocks.Lock lock = SpinLocks.lockFor(count);
        assertTrue(lock != null && HeldLocks.holds(lock), "Thread A holds lock after acquire");

        // Thread A releases unobserved.
        count.set(0);

        CountDownLatch swapDone = new CountDownLatch(1);
        CountDownLatch verifyDone = new CountDownLatch(1);
        SpinLocks.setTestHookAfterSwap(() -> {
            swapDone.countDown();
            try {
                assertTrue(verifyDone.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        Thread threadB = new Thread(() -> {
            assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(count, 0, 1));
        });
        threadB.start();

        assertTrue(swapDone.await(5, TimeUnit.SECONDS));
        assertTrue(count.get() == 1, "count was swapped to 1 by Thread B");
        assertFalse(HeldLocks.holds(lock),
                "Thread A must be revoked: B won the swap even before writing itself as holder (#621)");
        assertFalse(lock.stillHeld(), "stillHeld() must return false on thread A");

        verifyDone.countDown();
        threadB.join();
    }

    @Test
    @DisplayName("a contender that saw the flag free does not revoke a holder that won after it looked (#621)")
    void contenderThatSawTheFlagFreeDoesNotRevokeAHolderThatWonAfterItLooked() throws Exception {
        AtomicBoolean flag = new AtomicBoolean();
        assertTrue(TelemetryRegistry.compareAndSetAtomicBoolean(flag, false, true));
        SpinLocks.Lock lock = SpinLocks.lockFor(flag);
        assertTrue(lock != null && HeldLocks.holds(lock), "Thread A holds lock after acquire");

        // Thread A releases unobserved, leaving a stale holder behind for B to find.
        flag.set(false);

        CountDownLatch contenderChecked = new CountDownLatch(1);
        CountDownLatch holderWon = new CountDownLatch(1);
        Thread threadB = new Thread(() ->
                assertFalse(TelemetryRegistry.compareAndSetAtomicBoolean(flag, false, true),
                        "A took the flag while B was paused, so B's swap must fail"),
                "spin-lock-contender");
        SpinLocks.setTestHookBeforeRevoke(() -> {
            if (Thread.currentThread() != threadB) {
                return;
            }
            // B has read the stale holder and seen the flag free; A now wins and declares.
            contenderChecked.countDown();
            try {
                assertTrue(holderWon.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        threadB.start();
        assertTrue(contenderChecked.await(5, TimeUnit.SECONDS));

        assertTrue(TelemetryRegistry.compareAndSetAtomicBoolean(flag, false, true),
                "A wins the flag while B is paused between its check and its revocation");
        holderWon.countDown();
        threadB.join();

        assertTrue(flag.get(), "A still holds the flag");
        assertTrue(lock.stillHeld(),
                "B saw the flag free before A won, so what B may revoke is only the hold that had "
                        + "already ended; revoking A's live hold would report A's guarded writes");
        assertTrue(HeldLocks.holds(lock), "A's lockset must still contain the spinlock");
    }

    /**
     * #658: a contender reads the flag locked, and before its swap lands the holder releases
     * through a value-returning form. The release must be observed, so that from the contender's
     * swap until it writes its stamp the old holder does not pass re-confirmation.
     */
    @TestFactory
    @DisplayName("a release through a value-returning form between a contender's check and its swap revokes the holder (#658)")
    Stream<DynamicTest> releaseBetweenAContendersCheckAndItsSwapRevokesTheHolder() {
        return Stream.of(
                atomicIntegerCase("AtomicInteger.getAndSet(0)",
                        count -> TelemetryRegistry.getAndSetAtomicInteger(count, 0)),
                atomicIntegerCase("AtomicInteger.getAndAdd(-1)",
                        count -> TelemetryRegistry.getAndAddAtomicInteger(count, -1)),
                atomicIntegerCase("AtomicInteger.addAndGet(-1)",
                        count -> TelemetryRegistry.addAndGetAtomicInteger(count, -1)),
                atomicIntegerCase("AtomicInteger.getAndDecrement()",
                        TelemetryRegistry::getAndDecrementAtomicInteger),
                atomicIntegerCase("AtomicInteger.decrementAndGet()",
                        TelemetryRegistry::decrementAndGetAtomicInteger),
                atomicIntegerCase("AtomicInteger.compareAndExchange(1, 0)",
                        count -> TelemetryRegistry.compareAndExchangeAtomicInteger(count, 1, 0)),
                atomicIntegerCase("AtomicInteger.weakCompareAndSetPlain(1, 0)", count -> spinUntil(
                        () -> TelemetryRegistry.weakCompareAndSetPlainAtomicInteger(count, 1, 0))),
                atomicIntegerCase("AtomicInteger.weakCompareAndSetVolatile(1, 0)", count -> spinUntil(
                        () -> TelemetryRegistry.weakCompareAndSetVolatileAtomicInteger(count, 1, 0))),
                atomicBooleanCase("AtomicBoolean.compareAndExchange(true, false)",
                        flag -> TelemetryRegistry.compareAndExchangeAtomicBoolean(flag, true, false)),
                atomicBooleanCase("AtomicBoolean.weakCompareAndSetPlain(true, false)", flag -> spinUntil(
                        () -> TelemetryRegistry.weakCompareAndSetPlainAtomicBoolean(flag, true, false))),
                atomicBooleanCase("AtomicBoolean.weakCompareAndSetVolatile(true, false)", flag -> spinUntil(
                        () -> TelemetryRegistry.weakCompareAndSetVolatileAtomicBoolean(flag, true, false))),
                varHandleCase("VarHandle.getAndSet(bean, 0)",
                        bean -> TelemetryRegistry.getAndSetInt(INT_HANDLE, bean, 0)),
                varHandleCase("VarHandle.getAndAdd(bean, -1)",
                        bean -> TelemetryRegistry.getAndAddInt(INT_HANDLE, bean, -1)),
                varHandleCase("VarHandle.compareAndExchange(bean, 1, 0)",
                        bean -> TelemetryRegistry.compareAndExchangeInt(INT_HANDLE, bean, 1, 0)),
                varHandleCase("VarHandle.weakCompareAndSet(bean, 1, 0)", bean -> spinUntil(
                        () -> TelemetryRegistry.weakCompareAndSetInt(INT_HANDLE, bean, 1, 0))),
                varHandleCase("VarHandle.weakCompareAndSetPlain(bean, 1, 0)", bean -> spinUntil(
                        () -> TelemetryRegistry.weakCompareAndSetPlainInt(INT_HANDLE, bean, 1, 0))),
                updaterCase("AtomicIntegerFieldUpdater.getAndSet(bean, 0)",
                        (updater, bean) -> TelemetryRegistry.getAndSetIntUpdater(updater, bean, 0)),
                updaterCase("AtomicIntegerFieldUpdater.getAndAdd(bean, -1)",
                        (updater, bean) -> TelemetryRegistry.getAndAddIntUpdater(updater, bean, -1)),
                updaterCase("AtomicIntegerFieldUpdater.addAndGet(bean, -1)",
                        (updater, bean) -> TelemetryRegistry.addAndGetIntUpdater(updater, bean, -1)),
                updaterCase("AtomicIntegerFieldUpdater.getAndDecrement(bean)",
                        TelemetryRegistry::getAndDecrementIntUpdater),
                updaterCase("AtomicIntegerFieldUpdater.decrementAndGet(bean)",
                        TelemetryRegistry::decrementAndGetIntUpdater),
                updaterCase("AtomicIntegerFieldUpdater.weakCompareAndSet(bean, 1, 0)", (updater, bean) -> spinUntil(
                        () -> TelemetryRegistry.weakCompareAndSetIntUpdater(updater, bean, 1, 0))));
    }

    private static void spinUntil(BooleanSupplier attempt) {
        while (!attempt.getAsBoolean()) {
            Thread.onSpinWait();
        }
    }

    private static DynamicTest atomicIntegerCase(String form, Consumer<AtomicInteger> release) {
        return DynamicTest.dynamicTest(form, () -> {
            AtomicInteger count = new AtomicInteger();
            assertReleaseBetweenCheckAndSwapRevokes(form,
                    () -> TelemetryRegistry.compareAndSetAtomicInteger(count, 0, 1),
                    () -> SpinLocks.lockFor(count), () -> release.accept(count));
        });
    }

    private static DynamicTest atomicBooleanCase(String form, Consumer<AtomicBoolean> release) {
        return DynamicTest.dynamicTest(form, () -> {
            AtomicBoolean flag = new AtomicBoolean();
            assertReleaseBetweenCheckAndSwapRevokes(form,
                    () -> TelemetryRegistry.compareAndSetAtomicBoolean(flag, false, true),
                    () -> SpinLocks.lockFor(flag), () -> release.accept(flag));
        });
    }

    private static DynamicTest varHandleCase(String form, Consumer<HolderBean> release) {
        return DynamicTest.dynamicTest(form, () -> {
            HolderBean bean = new HolderBean();
            assertReleaseBetweenCheckAndSwapRevokes(form,
                    () -> TelemetryRegistry.compareAndSetInt(INT_HANDLE, bean, 0, 1),
                    () -> SpinLocks.lockFor(bean, SpinLocks.fieldOf(INT_HANDLE)),
                    () -> release.accept(bean));
        });
    }

    private static DynamicTest updaterCase(String form,
            BiConsumer<AtomicIntegerFieldUpdater<HolderBean>, HolderBean> release) {
        return DynamicTest.dynamicTest(form, () -> {
            AtomicIntegerFieldUpdater<HolderBean> updater =
                    AtomicIntegerFieldUpdater.newUpdater(HolderBean.class, "busy");
            HolderBean bean = new HolderBean();
            assertReleaseBetweenCheckAndSwapRevokes(form,
                    () -> {
                        TelemetryRegistry.atomicUpdaterBound(updater, "HolderBean.busy");
                        return TelemetryRegistry.compareAndSetIntUpdater(updater, bean, 0, 1);
                    },
                    () -> SpinLocks.lockFor(bean, "HolderBean.busy"),
                    () -> release.accept(updater, bean));
        });
    }

    /**
     * Runs the #658 interleaving: A holds; a contender reads the flag locked and pauses before its
     * swap; A releases through {@code release}; the contender's swap lands and it pauses before
     * writing its stamp. In that span A must neither pass re-confirmation nor keep the lock in its
     * lockset.
     */
    private static void assertReleaseBetweenCheckAndSwapRevokes(String form, BooleanSupplier acquire,
            Supplier<SpinLocks.Lock> lockOf, Runnable release) throws InterruptedException {
        SpinLocks.resetForTesting();
        HeldLocks.clear();
        CountDownLatch checked = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        CountDownLatch swapped = new CountDownLatch(1);
        CountDownLatch verified = new CountDownLatch(1);
        AtomicBoolean contenderWon = new AtomicBoolean();
        Thread contender = new Thread(() -> contenderWon.set(acquire.getAsBoolean()),
                "spin-lock-contender");
        try {
            assertTrue(acquire.getAsBoolean(), "A takes the flag");
            SpinLocks.Lock lock = lockOf.get();
            assertTrue(lock != null && HeldLocks.holds(lock), "A holds the lock after its acquire");

            SpinLocks.setTestHookAfterCheck(() -> pauseOn(contender, checked, released));
            SpinLocks.setTestHookAfterSwap(() -> pauseOn(contender, swapped, verified));
            contender.start();
            assertTrue(checked.await(5, TimeUnit.SECONDS), "the contender checked the flag while A held it");

            release.run();
            released.countDown();
            assertTrue(swapped.await(5, TimeUnit.SECONDS), "the contender's swap landed after A's release");

            boolean stillHeld = lock.stillHeld();
            boolean inLockset = HeldLocks.holds(lock);
            verified.countDown();
            contender.join(5_000);

            assertFalse(stillHeld, "A released through " + form + " after the contender checked the "
                    + "flag and before its swap; from that swap until the contender's stamp write, A "
                    + "must not pass re-confirmation, or its unguarded accesses look guarded (#658)");
            assertFalse(inLockset, "the observed release through " + form + " must leave A's lockset");
            assertTrue(contenderWon.get(), "the contender's swap must win once A released");
        } finally {
            released.countDown();
            verified.countDown();
            contender.join(5_000);
            SpinLocks.resetForTesting();
            HeldLocks.clear();
        }
    }

    private static void pauseOn(Thread thread, CountDownLatch reached, CountDownLatch resume) {
        if (Thread.currentThread() != thread) {
            return;
        }
        reached.countDown();
        try {
            assertTrue(resume.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }


    @Test
    @DisplayName("an updater nothing bound resolves to the field it really swaps, or to nothing (#659)")
    void unboundUpdaterResolvesToItsOwnFieldOrNothing() {
        // Nothing records the binding, as for an updater made before the agent attached. The only
        // answer that may come back is the field the updater swaps, read from the updater itself;
        // this module's tests run without java.util.concurrent.atomic opened, so here that read is
        // refused and the updater must stay unresolved rather than be guessed from the receiver.
        String resolved = SpinLocks.fieldOf(baseStateUpdater());
        boolean readable = AtomicIntegerFieldUpdater.class.getModule()
                .isOpen("java.util.concurrent.atomic", SpinLocks.class.getModule());
        if (readable) {
            assertEquals(BASE_STATE, resolved);
        } else {
            assertNull(resolved, "an updater whose target cannot be read must not be named");
        }
    }

    @Test
    @DisplayName("an updater whose binding ran woven keeps the field that binding named (#558)")
    void boundUpdaterKeepsItsBinding() {
        AtomicIntegerFieldUpdater<ResolveSub> updater =
                AtomicIntegerFieldUpdater.newUpdater(ResolveSub.class, "busy");
        TelemetryRegistry.atomicUpdaterBound(updater, SUB_BUSY);

        assertEquals(SUB_BUSY, SpinLocks.fieldOf(updater));
    }
}
