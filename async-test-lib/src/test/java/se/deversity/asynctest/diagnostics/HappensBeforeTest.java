package se.deversity.asynctest.diagnostics;

import java.lang.ref.ReferenceQueue;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.IsolatedJvm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The ordering model on its own: which pairs of stamped accesses it calls ordered.
 *
 * <p>Every edge here is made by hand, on real threads, because that is the only way to put two
 * stamps on two threads; the agent-fed sources are pinned where the hooks are. Each positive case
 * has a twin that differs by the one call the edge comes from, since an ordering model that says
 * "ordered" too readily hides races, which is worse than having none.
 */
@IsolatedJvm("measures allocation or used heap, which the classes that ran before it change")
class HappensBeforeTest {

    /** One stamped access, as a detector would hold it. */
    private record Recorded(long orderThread, boolean orderWrite,
                            HappensBefore.@Nullable Stamp orderStamp)
            implements HappensBefore.Access {
    }

    private static Recorded stampHere(boolean write) {
        return new Recorded(Thread.currentThread().threadId(), write, HappensBefore.current());
    }

    private static Recorded onNewThread(Step before, boolean write,
                                        Step after) throws InterruptedException {
        AtomicReference<Recorded> seen = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                before.run();
                seen.set(stampHere(write));
                after.run();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });
        thread.start();
        thread.join();
        return seen.get();
    }

    @FunctionalInterface
    private interface Step {
        void run() throws InterruptedException;
    }

    private static boolean ordered(Recorded earlier, Recorded later) {
        return HappensBefore.ordered(earlier.orderThread(), earlier.orderStamp(),
                later.orderThread(), later.orderStamp());
    }

    /** A thread that equals every other one of its class. */
    private static final class Alike extends Thread {

        Alike(Runnable work) {
            super(work);
        }

        @Override
        public int hashCode() {
            return 1;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Alike;
        }
    }

    @Test
    @DisplayName("two threads that equal each other have a clock each, and a start each (#2295)")
    void threadsThatEqualEachOther() throws InterruptedException {
        AtomicReference<Recorded> first = new AtomicReference<>();
        AtomicReference<Recorded> second = new AtomicReference<>();
        Alike one = new Alike(() -> first.set(stampHere(true)));
        Alike two = new Alike(() -> second.set(stampHere(true)));
        one.start();
        one.join();
        Recorded beforeTheSecond = stampHere(true);
        HappensBefore.fork(two);
        two.start();
        two.join();

        assertFalse(ordered(first.get(), second.get()), "the second knows nothing of the first");
        assertTrue(ordered(beforeTheSecond, second.get()), "it knows of the start");
        HappensBefore.join(two);
        assertTrue(ordered(second.get(), stampHere(true)));
        assertFalse(ordered(first.get(), stampHere(true)), "only the second was joined");
        HappensBefore.join(one);
        assertTrue(ordered(first.get(), stampHere(true)));
    }

    @Test
    @DisplayName("an access before a release is ordered before an access after the matching acquire")
    void releaseThenAcquireOrders() throws InterruptedException {
        Object box = new Object();
        Recorded writer = onNewThread(() -> { }, true, () -> HappensBefore.release(box));
        Recorded reader = onNewThread(() -> HappensBefore.acquire(box), false, () -> { });

        assertTrue(ordered(writer, reader),
                "the reader acquired what the writer released after its write");
    }

    @Test
    @DisplayName("without the acquire the same two accesses are not ordered")
    void noAcquireNoOrder() throws InterruptedException {
        Object box = new Object();
        Recorded writer = onNewThread(() -> { }, true, () -> HappensBefore.release(box));
        Recorded reader = onNewThread(() -> { }, false, () -> { });

        assertFalse(ordered(writer, reader),
                "a release nobody acquired orders nothing; the two threads merely ran in turn");
    }

    @Test
    @DisplayName("an access after the release is not published by it")
    void accessAfterReleaseIsNotOrdered() throws InterruptedException {
        Object box = new Object();
        Recorded late = onNewThread(() -> HappensBefore.release(box), true, () -> { });
        Recorded reader = onNewThread(() -> HappensBefore.acquire(box), false, () -> { });

        assertFalse(ordered(late, reader),
                "the write came after the release, so the acquire says nothing about it");
    }

    @Test
    @DisplayName("releasing through one object orders nothing for an acquire of another")
    void differentObjectsDoNotOrder() throws InterruptedException {
        Object box = new Object();
        Object other = new Object();
        Recorded writer = onNewThread(() -> { }, true, () -> HappensBefore.release(box));
        Recorded reader = onNewThread(() -> HappensBefore.acquire(other), false, () -> { });

        assertFalse(ordered(writer, reader), "the model compares synchronization objects by identity");
    }

    @Test
    @DisplayName("a volatile field's release reaches a read of that field and of no other (#742)")
    void aVolatileClockIsPerField() throws InterruptedException {
        Object holder = new Object();
        Recorded writer = onNewThread(() -> { }, true,
                () -> HappensBefore.releaseVolatile(holder, "com.example.Holder.ready"));
        Recorded sameField = onNewThread(
                () -> HappensBefore.acquireVolatile(holder, "ready"), false, () -> { });
        Recorded otherField = onNewThread(
                () -> HappensBefore.acquireVolatile(holder, "com.example.Holder.other"), false, () -> { });
        Recorded wholeObject = onNewThread(() -> HappensBefore.acquire(holder), false, () -> { });

        assertTrue(ordered(writer, sameField),
                "the same field by its simple name: the qualifier depends on the call site");
        assertFalse(ordered(writer, otherField), "another volatile field published nothing");
        assertFalse(ordered(writer, wholeObject), "nor does the object's own hand-off clock");
    }

    /**
     * #813 item 2, pinned: when two writes store the same value, a read of it takes the later
     * release. A release is recorded before its store, so in the instructions between a writer's
     * release and its store a read of the earlier writer's equal value is ordered after the later
     * writer too. Nothing in the record tells the two apart, and a hook after the store would only
     * narrow the window, since the read's own hook runs after its load. Known over-ordering.
     */
    @Test
    @DisplayName("two releases of one value: a read of it is ordered after the later one (#813 item 2, known)")
    void aValueStoredTwiceIsAcquiredFromTheLaterRelease() throws InterruptedException {
        Object holder = new Object();
        Recorded first = onNewThread(() -> { }, true,
                () -> HappensBefore.releaseVolatile(holder, "Holder.flag", 1L));
        Recorded second = onNewThread(() -> { }, true,
                () -> HappensBefore.releaseVolatile(holder, "Holder.flag", 1L));
        Recorded reader = onNewThread(
                () -> HappensBefore.acquireVolatile(holder, "Holder.flag", 1L), false, () -> { });

        assertTrue(ordered(second, reader), "the later release of the value is the one acquired");
        assertTrue(ordered(first, reader), "and through it the earlier one");
    }

    @Test
    @DisplayName("a subclass field that shadows its superclass's has its own clock (#813 item 5)")
    void twoFieldsOfOneObjectSharingASimpleNameHaveTwoClocks() throws InterruptedException {
        Object holder = new Object();
        Recorded writer = onNewThread(() -> { }, true,
                () -> HappensBefore.releaseVolatile(holder, "com.example.Sub.ready"));
        Recorded shadowed = onNewThread(
                () -> HappensBefore.acquireVolatile(holder, "com.example.Base.ready"), false, () -> { });
        Recorded sameDeclaringClass = onNewThread(
                () -> HappensBefore.acquireVolatile(holder, "Sub.ready"), false, () -> { });

        assertFalse(ordered(writer, shadowed),
                "Base.ready is another field; the agent names a field by its declaring class");
        assertTrue(ordered(writer, sameDeclaringClass),
                "a qualifier that is a suffix of the other names the same field");
    }

    @Test
    @DisplayName("a volatile read receives the write whose value it returned, and no later one (#742)")
    void aVolatileReadIsMatchedByTheValueItReturned() throws InterruptedException {
        Object holder = new Object();
        Recorded first = onNewThread(() -> { }, true,
                () -> HappensBefore.releaseVolatile(holder, "Holder.state", 1L));
        Recorded second = onNewThread(() -> { }, true,
                () -> HappensBefore.releaseVolatile(holder, "Holder.state", 2L));
        Recorded sawSecond = onNewThread(
                () -> HappensBefore.acquireVolatile(holder, "Holder.state", 2L), false, () -> { });
        Recorded sawFirst = onNewThread(
                () -> HappensBefore.acquireVolatile(holder, "Holder.state", 1L), false, () -> { });
        Recorded sawNeither = onNewThread(
                () -> HappensBefore.acquireVolatile(holder, "Holder.state", 0L), false, () -> { });

        assertTrue(ordered(second, sawSecond), "the read returned what the second write stored");
        assertTrue(ordered(first, sawSecond),
                "and a volatile read synchronizes with every earlier write of the field too");
        assertTrue(ordered(first, sawFirst),
                "the first value, which a read returns while the second writer has released and "
                        + "not yet stored, receives the first write");
        assertFalse(ordered(second, sawFirst), "but not the second, which that read never saw");
        assertFalse(ordered(first, sawNeither) || ordered(second, sawNeither),
                "a value neither write stored, the field's initial one, receives nothing");
    }

    @Test
    @DisplayName("a read behind three pending writers takes the write it saw; behind four, the limit (#813)")
    void aReadLooksBackOverTheLastFourReleases() throws InterruptedException {
        Object holder = new Object();
        Recorded stored = onNewThread(() -> { }, true,
                () -> HappensBefore.releaseVolatile(holder, "Holder.state", 1L));
        for (long pending = 2L; pending <= 4L; pending++) {
            long value = pending;
            onNewThread(() -> { }, false,
                    () -> HappensBefore.releaseVolatile(holder, "Holder.state", value));
        }
        Recorded behindThree = onNewThread(
                () -> HappensBefore.acquireVolatile(holder, "Holder.state", 1L), false, () -> { });
        onNewThread(() -> { }, false,
                () -> HappensBefore.releaseVolatile(holder, "Holder.state", 5L));
        Recorded behindFour = onNewThread(
                () -> HappensBefore.acquireVolatile(holder, "Holder.state", 1L), false, () -> { });

        assertTrue(ordered(stored, behindThree),
                "three later writers released and none stored, so the field still holds 1 and the "
                        + "read synchronizes with the write that stored it");
        assertFalse(ordered(stored, behindFour),
                "the documented limit: the field keeps its last four releases, and with four "
                        + "writers in the window at once the one that stored 1 is gone, so the read "
                        + "acquires nothing, which can only add a finding");
    }

    @Test
    @DisplayName("a value stored over and over leaves the release of the value before it in reach")
    void aValueStoredOverAndOverHidesNoOther() throws InterruptedException {
        Object lock = new Object();
        // let go of by storing 0, while others keep trying getAndSet(1)
        Recorded letGo = onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(lock, "value", 0L));
        List<Recorded> trying = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            trying.add(onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(lock, "value", 1L)));
        }
        Recorded took = onNewThread(() -> HappensBefore.acquireVolatile(lock, "value", 0L), false, () -> { });
        Recorded failed = onNewThread(() -> HappensBefore.acquireVolatile(lock, "value", 1L), false, () -> { });

        assertTrue(ordered(letGo, took), "its getAndSet(1) returned the 0 that was stored");
        for (Recorded one : trying) {
            assertFalse(ordered(one, took), "which was there before the 1");
            assertTrue(ordered(one, failed), "a read of the 1 comes after all who had stored it");
        }
    }

    @Test
    @DisplayName("a withdrawn store of a value stored before leaves the others' releases of it")
    void aWithdrawnRepeatLeavesTheOthers() throws InterruptedException {
        Object slot = new Object();
        Recorded first = onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(slot, "value", 1L));
        Recorded second = onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(slot, "value", 1L));
        Recorded third = onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(slot, "value", 1L));
        Recorded lost = onNewThread(() -> { }, true, () -> {
            HappensBefore.releaseAttempted(slot, "value", 1L);
            HappensBefore.withdrawVolatile(slot, "value");
        });
        Recorded reader = onNewThread(() -> HappensBefore.acquireVolatile(slot, "value", 1L), false, () -> { });

        assertTrue(ordered(first, reader) && ordered(second, reader) && ordered(third, reader));
        assertFalse(ordered(lost, reader), "it stored nothing");
    }

    @Test
    @DisplayName("a store that others tried to make too, in vain, keeps its release (#1316)")
    void aStoreBetweenLostAttemptsKeepsItsRelease() throws InterruptedException {
        Object count = new Object();
        Recorded before = onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(count, "value", 2L));
        List<Recorded> lost = new ArrayList<>();
        // the one whose swap from 2 to 1 won, and two that had read the 2 as well
        Recorded won = onNewThread(() -> { }, true, () -> HappensBefore.releaseAttempted(count, "value", 1L));
        lost.add(onNewThread(() -> { }, true, () -> {
            HappensBefore.releaseAttempted(count, "value", 1L);
            lost.add(onNewThread(() -> { }, true, () -> {
                HappensBefore.releaseAttempted(count, "value", 1L);
                HappensBefore.withdrawVolatile(count, "value");
            }));
            HappensBefore.withdrawVolatile(count, "value");
        }));
        Recorded last = onNewThread(() -> HappensBefore.acquireVolatile(count, "value", 1L), false, () -> { });

        assertTrue(ordered(before, last) && ordered(won, last), "whoever reads the 1 comes after the one that stored it");
        assertEquals(2, lost.size());
        for (Recorded one : lost) {
            assertFalse(ordered(one, last), "it stored nothing");
        }
    }

    @Test
    @DisplayName("a store stays in reach however many attempts behind it were lost")
    void aStoreBehindManyLostAttemptsKeepsItsRelease() throws InterruptedException {
        for (int losers = 0; losers <= 2 * FieldRelease.KEPT; losers++) {
            Object count = new Object();
            Recorded before = onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(count, "value", 1L));
            Recorded won = onNewThread(() -> { }, true, () -> HappensBefore.releaseAttempted(count, "value", 2L));
            loseAtOnce(count, losers);
            Recorded reader = onNewThread(() -> HappensBefore.acquireVolatile(count, "value", 2L), false, () -> { });
            Recorded next = onNewThread(() -> { }, true, () -> HappensBefore.releaseAttempted(count, "value", 3L));
            Recorded last = onNewThread(() -> HappensBefore.acquireVolatile(count, "value", 3L), false, () -> { });

            assertTrue(ordered(before, reader) && ordered(won, reader), losers + " lost: whoever reads the 2 comes after its store");
            assertTrue(ordered(before, last) && ordered(won, last) && ordered(next, last), losers + " lost: and so does who reads the 3");
        }
    }

    /** That many threads at once try to store a 2 that is there already, and withdraw in the opposite order. */
    private static void loseAtOnce(Object count, int losers) throws InterruptedException {
        if (losers > 0) {
            onNewThread(() -> { }, true, () -> {
                HappensBefore.releaseAttempted(count, "value", 2L);
                loseAtOnce(count, losers - 1);
                HappensBefore.withdrawVolatile(count, "value");
            });
        }
    }

    @Test
    @DisplayName("a lost attempt to store what an earlier store had stored leaves that one's release")
    void aLostAttemptLeavesAnEarlierStoreOfItsValue() throws InterruptedException {
        Object slot = new Object();
        Recorded first = onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(slot, "value", 2L));
        onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(slot, "value", 1L));
        onNewThread(() -> { }, true, () -> {
            HappensBefore.releaseAttempted(slot, "value", 2L);
            HappensBefore.withdrawVolatile(slot, "value");
        });
        Recorded late = onNewThread(() -> HappensBefore.acquireVolatile(slot, "value", 2L), false, () -> { });

        assertTrue(ordered(first, late), "it had read the first 2 and looks for its release only now");
    }

    /** Threads that each count one on, from {@code first} to {@code last}. {@return what each did before that} */
    private static Map<Long, Recorded> countOn(Object count, long first, long last) throws InterruptedException {
        Map<Long, Recorded> counted = new HashMap<>();
        for (long value = first; value <= last; value++) {
            long next = value;
            counted.put(next, onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(count, "value", next)));
        }
        return counted;
    }

    /** A thread notes what was released, reads the number {@code read} once it is there, and looks when {@code last} is. */
    private static Recorded lateReader(Object count, long read, long last, Map<Long, Recorded> counted) throws InterruptedException {
        AtomicReference<Object> before = new AtomicReference<>();
        return onNewThread(() -> {
            before.set(HappensBefore.releasedSoFar(count, "value"));
            counted.putAll(countOn(count, read, last));
            HappensBefore.acquireVolatile(count, "value", read, before.get());
        }, false, () -> { });
    }

    @Test
    @DisplayName("a reader of a number that others count on comes after the store it read, however many come before it looks")
    void aLateReaderOfACounterIsOrdered() throws InterruptedException {
        Object count = new Object();
        Map<Long, Recorded> counted = countOn(count, 1, 6);
        Recorded first = lateReader(count, 7, 40, counted);
        for (long value = 1; value <= 7; value++) {
            assertTrue(ordered(counted.get(value), first), "it read the 7, and " + value + " was stored before that");
        }
        assertFalse(ordered(counted.get(40L), first), "the oldest one still kept is what it takes, not the latest");
        // The first one that came too late made the counter keep more, so the next one takes no more than what it read.
        counted.putAll(countOn(count, 41, 44));
        Recorded second = lateReader(count, 45, 70, counted);
        Recorded unaware = onNewThread(() -> HappensBefore.acquireVolatile(count, "value", 60L), false, () -> { });
        for (long value = 1; value <= 70; value++) {
            assertEquals(value <= 45, ordered(counted.get(value), second), "it read the 45 after the " + value);
            assertEquals(value <= 60, ordered(counted.get(value), unaware), "it read the 60 after the " + value);
        }
        Recorded third = lateReader(count, 71, 400, counted);
        for (long value = 1; value <= 71; value++) {
            assertTrue(ordered(counted.get(value), third), "it read the 71, and " + value + " was stored before that");
        }
        assertFalse(ordered(counted.get(400L), third), "nor does this one take the latest");
    }

    @Test
    @DisplayName("a reader of a slot that others swap comes after the store it read, however many come before it looks")
    void aLateReaderOfASlotIsOrdered() throws InterruptedException {
        Object slot = new Object();
        List<Object> stored = new ArrayList<>();
        List<Recorded> storing = new ArrayList<>();
        AtomicReference<Object> before = new AtomicReference<>();
        Step storeOne = () -> {
            Object next = new Object();
            stored.add(next);
            storing.add(onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatileReference(slot, "value", next)));
        };
        for (int i = 0; i < 6; i++) {
            storeOne.run();
        }
        Recorded late = onNewThread(() -> {
            before.set(HappensBefore.releasedSoFar(slot, "value"));
            for (int i = 0; i < 200; i++) {
                storeOne.run();
            }
            HappensBefore.acquireVolatileReference(slot, "value", stored.get(6), before.get());
        }, false, () -> { });
        Recorded unseen = onNewThread(() -> {
            Object now = HappensBefore.releasedSoFar(slot, "value");
            HappensBefore.acquireVolatileReference(slot, "value", new Object(), now);
        }, false, () -> { });

        for (int i = 0; i <= 6; i++) {
            assertTrue(ordered(storing.get(i), late), "it read the one stored as the 6th, after the " + i + "th");
        }
        assertFalse(ordered(storing.get(205), late), "the oldest one still kept is what it takes, not the latest");
        assertFalse(ordered(storing.get(0), unseen), "nobody released what this one read");
    }

    @Test
    @DisplayName("a number that no release stored orders its reader after nobody")
    void aNumberFromAnUnseenStoreOrdersNobody() throws InterruptedException {
        Object count = new Object();
        Map<Long, Recorded> counted = countOn(count, 1, 40);
        Recorded unseen = onNewThread(() -> {
            Object before = HappensBefore.releasedSoFar(count, "value");
            HappensBefore.acquireVolatile(count, "value", 500L, before);
        }, false, () -> { });
        Object fresh = new Object();
        AtomicReference<Map<Long, Recorded>> later = new AtomicReference<>();
        Recorded initial = onNewThread(() -> {
            Object before = HappensBefore.releasedSoFar(fresh, "value");
            later.set(countOn(fresh, 1, 40));
            HappensBefore.acquireVolatile(fresh, "value", 0L, before);
        }, false, () -> { });

        for (long value = 1; value <= 40; value++) {
            assertFalse(ordered(counted.get(value), unseen), "nobody released the 500");
            assertFalse(ordered(later.get().get(value), initial), "the 0 was there from the start");
        }
    }

    @Test
    @DisplayName("a reader that looked before the first release, and came back after many, comes after what it read")
    void aReaderEarlierThanTheFirstReleaseIsOrdered() throws InterruptedException {
        for (boolean reference : List.of(false, true)) {
            Object slot = new Object();
            List<Object> stored = new ArrayList<>();
            List<Recorded> storing = new ArrayList<>();
            Recorded late = onNewThread(() -> {
                Object before = HappensBefore.releasedSoFar(slot, "value");
                for (long value = 1; value <= 40; value++) {
                    long next = value;
                    Object object = new Object();
                    stored.add(object);
                    storing.add(onNewThread(() -> { }, true, () -> {
                        if (reference) {
                            HappensBefore.releaseVolatileReference(slot, "value", object);
                        } else {
                            HappensBefore.releaseVolatile(slot, "value", next);
                        }
                    }));
                }
                if (reference) {
                    HappensBefore.acquireVolatileReference(slot, "value", stored.get(4), before);
                } else {
                    HappensBefore.acquireVolatile(slot, "value", 5L, before);
                }
            }, false, () -> { });
            for (int i = 0; i < 5; i++) {
                assertTrue(ordered(storing.get(i), late), "it read the 5th, after the " + i + "th, a reference: " + reference);
            }
            assertFalse(ordered(storing.get(39), late), "the oldest one still kept is what it takes, not the latest");
        }
    }

    @Test
    @DisplayName("a number nobody released costs little to look for, though the counter keeps more after a reader came too late")
    void aNumberFromAnUnseenStoreIsSoonLookedFor() throws InterruptedException {
        Object count = new Object();
        Recorded beginning = onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(count, "value", 1L));
        for (long value = 2; value <= 1_100; value++) {
            HappensBefore.releaseVolatile(count, "value", value);
            if (value == 10) {
                HappensBefore.acquireVolatile(count, "value", -1L); // too late for whatever it read: more is kept from here on
            }
        }
        // With 1,024 of them kept, each look took some 5 microseconds, and so a million 5 s.
        assertTimeout(Duration.ofSeconds(3), () -> {
            for (int i = 0; i < 1_000_000; i++) {
                Object before = HappensBefore.releasedSoFar(count, "value");
                HappensBefore.acquireVolatile(count, "value", 0L, before);
            }
        });
        Recorded released = onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(count, "value", 0L));
        countOn(count, 2_000, 2_010);
        Recorded reader = onNewThread(() -> HappensBefore.acquireVolatile(count, "value", 0L), false, () -> { });

        assertTrue(ordered(released, reader), "now there is one that somebody released");
        assertTrue(ordered(beginning, reader));
    }

    @Test
    @DisplayName("a slot whose first store ever was attempted and lost has no release")
    void aLostFirstAttemptOrdersNobody() throws InterruptedException {
        Object slot = new Object();
        Recorded lost = onNewThread(() -> { }, true, () -> {
            HappensBefore.releaseAttempted(slot, "value", 1L);
            HappensBefore.withdrawVolatile(slot, "value");
        });
        Recorded reader = onNewThread(() -> HappensBefore.acquireVolatile(slot, "value", 1L), false, () -> { });
        assertFalse(ordered(lost, reader));
        assertSame(HappensBefore.releasedSoFar(new Object(), "value"), HappensBefore.releasedSoFar(slot, "value"));
    }

    @Test
    @DisplayName("a store that is no attempt cannot be withdrawn")
    void aStoreCannotBeWithdrawn() throws InterruptedException {
        Object slot = new Object();
        Recorded stored = onNewThread(() -> { }, true, () -> {
            HappensBefore.releaseVolatile(slot, "value", 3L);
            HappensBefore.withdrawVolatile(slot, "value");
        });
        Recorded reader = onNewThread(() -> HappensBefore.acquireVolatile(slot, "value", 3L), false, () -> { });

        assertTrue(ordered(stored, reader));
    }

    @Test
    @DisplayName("behind lost attempts, a value stored over and over still leaves the release before it in reach")
    void lostAttemptsBehindARepeatedStoreGiveUpTheirPlaces() throws InterruptedException {
        Object lock = new Object();
        Recorded letGo = onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(lock, "value", 0L));
        List<Recorded> stored = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            stored.add(onNewThread(() -> { }, true, () -> HappensBefore.releaseAttempted(lock, "value", 1L)));
            stored.add(onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(lock, "value", 1L)));
        }
        List<Recorded> took = new ArrayList<>();
        onNewThread(() -> { }, true, () -> {
            HappensBefore.releaseAttempted(lock, "value", 1L);
            took.add(onNewThread(() -> HappensBefore.acquireVolatile(lock, "value", 0L), false, () -> { }));
            HappensBefore.withdrawVolatile(lock, "value");
        });
        took.add(onNewThread(() -> HappensBefore.acquireVolatile(lock, "value", 0L), false, () -> { }));
        Recorded reader = onNewThread(() -> HappensBefore.acquireVolatile(lock, "value", 1L), false, () -> { });

        assertEquals(2, took.size());
        for (Recorded one : took) {
            assertTrue(ordered(letGo, one), "it read the 0");
        }
        for (Recorded one : stored) {
            assertFalse(ordered(one, took.get(0)));
            assertTrue(ordered(one, reader));
        }
    }

    @Test
    @DisplayName("a store that says nothing new stays when the attempt before it is withdrawn")
    void aStoreAfterAnAttemptOfTheSameValueStays() throws InterruptedException {
        Object slot = new Object();
        CountDownLatch attempted = new CountDownLatch(1);
        CountDownLatch stored = new CountDownLatch(1);
        Thread other = new Thread(() -> {
            HappensBefore.acquireVolatile(slot, "value", 0L);
            HappensBefore.releaseAttempted(slot, "value", 1L);
            attempted.countDown();
            try {
                stored.await();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            HappensBefore.withdrawVolatile(slot, "value");
        });
        Recorded first = onNewThread(() -> { }, true, () -> {
            HappensBefore.releaseVolatile(slot, "value", 0L);
            other.start();
            attempted.await();
            HappensBefore.releaseVolatile(slot, "value", 1L); // has recorded nothing since it stored the 0
            stored.countDown();
            other.join();
        });
        Recorded reader = onNewThread(() -> HappensBefore.acquireVolatile(slot, "value", 1L), false, () -> { });

        assertTrue(ordered(first, reader));
    }

    @Test
    @DisplayName("stores of an object do not push out that of another one that shares its hash")
    void repeatsAreOfTheVeryObject() throws InterruptedException {
        Map<Integer, Object> byHash = new HashMap<>();
        Object one = new Object();
        Object other = byHash.put(System.identityHashCode(one), one);
        while (other == null) { // some 60,000 objects
            one = new Object();
            other = byHash.put(System.identityHashCode(one), one);
        }
        Object repeated = one;
        Object before = other;
        Object slot = new Object();
        Recorded writer = onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatileReference(slot, "value", before));
        for (int i = 0; i < 3; i++) {
            onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatileReference(slot, "value", repeated));
        }
        Recorded reader = onNewThread(() -> HappensBefore.acquireVolatileReference(slot, "value", before), false, () -> { });

        assertTrue(ordered(writer, reader));
    }

    @Test
    @DisplayName("stores of 0 do not push out a store that did not say what it was of")
    void aStoreOfAnUnknownValueIsNoRepeat() throws InterruptedException {
        Object slot = new Object();
        Recorded writer = onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(slot, "value"));
        for (int i = 0; i < 3; i++) {
            onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(slot, "value", 0L));
        }
        Recorded reader = onNewThread(() -> HappensBefore.acquireVolatile(slot, "value", 42L), false, () -> { });

        assertTrue(ordered(writer, reader));
    }

    @Test
    @DisplayName("a reference read takes the release of that object only, not of one sharing its hash (#813)")
    void aReferenceIsMatchedByIdentity() throws InterruptedException {
        Object holder = new Object();
        Object stored = new Object();
        Object other = new Object();
        long sharedHash = System.identityHashCode(stored);
        Recorded writer = onNewThread(() -> { }, true,
                () -> HappensBefore.releaseVolatileReference(holder, "Holder.ref", stored));
        Recorded sawStored = onNewThread(
                () -> HappensBefore.acquireVolatileReference(holder, "Holder.ref", stored), false,
                () -> { });
        Recorded sawOther = onNewThread(
                () -> HappensBefore.acquireVolatileReference(holder, "Holder.ref", other), false,
                () -> { });
        Recorded byHashOnly = onNewThread(
                () -> HappensBefore.acquireVolatile(holder, "Holder.ref", sharedHash), false,
                () -> { });

        assertTrue(ordered(writer, sawStored), "the read returned the object the write stored");
        assertFalse(ordered(writer, sawOther), "another object, whatever its hash, was not stored");
        assertTrue(ordered(writer, byHashOnly),
                "a caller that has only the hash keeps the hash comparison it had");
    }

    @Test
    @DisplayName("a release that did not say what it stored matches any value read")
    void aReleaseWithoutAValueMatchesEveryRead() throws InterruptedException {
        Object holder = new Object();
        Recorded writer = onNewThread(() -> { }, true,
                () -> HappensBefore.releaseVolatile(holder, "Holder.state"));
        Recorded reader = onNewThread(
                () -> HappensBefore.acquireVolatile(holder, "Holder.state", 42L), false, () -> { });

        assertTrue(ordered(writer, reader),
                "a caller recording by hand releases without a value, and keeps the answer it had");
    }

    @Test
    @DisplayName("a volatile read stays acquired however many volatile fields the thread reads next (#805)")
    void anAcquiredReadIsNeverForgotten() throws InterruptedException {
        Object holder = new Object();
        Recorded writer = onNewThread(() -> { }, true,
                () -> HappensBefore.releaseVolatile(holder, "Holder.ready", 1L));
        Recorded reader = onNewThread(() -> {
            HappensBefore.acquireVolatile(holder, "Holder.ready", 1L);
            // More fields than the thread keeps clocks for at hand, so the first one is evicted.
            for (int i = 0; i <= HappensBefore.FIELD_CLOCK_CACHE; i++) {
                HappensBefore.acquireVolatile(new Object(), "Holder.ready", 1L);
            }
        }, false, () -> { });
        Recorded readAgain = onNewThread(() -> {
            HappensBefore.acquireVolatile(holder, "Holder.ready", 0L); // the older value: nothing
            for (int i = 0; i <= HappensBefore.FIELD_CLOCK_CACHE; i++) {
                HappensBefore.acquireVolatile(new Object(), "Holder.ready", 1L);
            }
            HappensBefore.acquireVolatile(holder, "Holder.ready", 1L);
        }, false, () -> { });

        assertTrue(ordered(writer, reader),
                "the acquire went into the thread's clock at the read; later reads take nothing away");
        assertTrue(ordered(writer, readAgain),
                "a field whose clock fell out of the thread's cache is found again at its next read");
    }

    @Test
    @DisplayName("a withdrawn release orders nothing, and leaves another thread's release in place (#742)")
    void aRetractedReleaseOrdersNothing() throws InterruptedException {
        Object box = new Object();
        Recorded kept = onNewThread(() -> { }, true, () -> HappensBefore.release(box));
        Recorded refused = onNewThread(() -> { }, true, () -> {
            HappensBefore.release(box);
            HappensBefore.retract(box); // the offer the release was made for was refused
        });
        Recorded reader = onNewThread(() -> HappensBefore.acquire(box), false, () -> { });

        assertFalse(ordered(refused, reader), "the hand-off never happened, so it orders nothing");
        assertTrue(ordered(kept, reader), "the earlier, accepted hand-off still orders its writer");
    }

    @Test
    @DisplayName("a release the thread has stamped an access after can no longer be withdrawn")
    void aReleaseFollowedByAnAccessStays() throws InterruptedException {
        Object box = new Object();
        Recorded writer = onNewThread(() -> { }, true, () -> {
            HappensBefore.release(box);
            HappensBefore.current();
            HappensBefore.retract(box);
        });
        Recorded reader = onNewThread(() -> HappensBefore.acquire(box), false, () -> { });

        assertTrue(ordered(writer, reader),
                "a withdrawal is only for the refused call that immediately follows its release");
    }

    @Test
    @DisplayName("a fork orders the parent's earlier accesses before the child's, and only those")
    void forkOrdersWhatCameBefore() throws InterruptedException {
        Recorded beforeFork = stampHere(true);
        AtomicReference<Recorded> child = new AtomicReference<>();
        Thread thread = new Thread(() -> child.set(stampHere(false)));
        HappensBefore.fork(thread);
        Recorded afterFork = stampHere(true);
        thread.start();
        thread.join();

        assertTrue(ordered(beforeFork, child.get()), "Thread.start publishes what came before it");
        assertFalse(ordered(afterFork, child.get()),
                "the parent's write after the fork races the child; ordering it would hide that");
    }

    @Test
    @DisplayName("an unforked child is not ordered after its parent")
    void noForkNoOrder() throws InterruptedException {
        Recorded parent = stampHere(true);
        Recorded child = onNewThread(() -> { }, false, () -> { });

        assertFalse(ordered(parent, child), "without the fork the model knows nothing of the start");
    }

    @Test
    @DisplayName("a join orders everything the finished child did before the parent's later accesses")
    void joinOrdersTheChild() throws InterruptedException {
        AtomicReference<Recorded> child = new AtomicReference<>();
        Thread thread = new Thread(() -> child.set(stampHere(true)));
        thread.start();
        thread.join();
        HappensBefore.join(thread);
        Recorded parent = stampHere(false);

        assertTrue(ordered(child.get(), parent), "a returned join publishes the whole child");
    }

    @Test
    @DisplayName("joining a thread that is still running orders nothing")
    void joinOfALiveThreadIsIgnored() throws InterruptedException {
        AtomicReference<Recorded> child = new AtomicReference<>();
        java.util.concurrent.CountDownLatch stamped = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread thread = new Thread(() -> {
            child.set(stampHere(true));
            stamped.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        thread.start();
        stamped.await();
        HappensBefore.join(thread);
        Recorded parent = stampHere(false);
        release.countDown();
        thread.join();

        assertFalse(ordered(child.get(), parent),
                "the child was alive, so its accesses after this point would have read as ordered too");
    }

    @Test
    @DisplayName("a stamp that does not know its own thread orders nothing")
    void foreignStampsAreNotEvidence() {
        Recorded here = stampHere(true);
        // What a record on another thread's behalf carries: the recorder's clock, not the
        // accessing thread's. It must not order the attributed thread's access.
        Recorded attributed = new Recorded(here.orderThread() + 1_000_000L, true, here.orderStamp());

        assertFalse(ordered(attributed, here));
        assertFalse(HappensBefore.ordered(1L, null, 2L, null), "no stamps, no order");
        assertTrue(HappensBefore.ordered(7L, null, 7L, null), "one thread is ordered by program order");
    }

    @Test
    @DisplayName("every conflicting pair ordered: a hand-off chain passes, one unordered write fails")
    void everyConflictOrderedFindsTheUnorderedPair() throws InterruptedException {
        Object box = new Object();
        Recorded first = onNewThread(() -> { }, true, () -> HappensBefore.release(box));
        Recorded second = onNewThread(() -> HappensBefore.acquire(box), false,
                () -> HappensBefore.release(box));
        Recorded third = onNewThread(() -> HappensBefore.acquire(box), true, () -> { });
        Recorded stray = onNewThread(() -> { }, false, () -> { });

        assertTrue(HappensBefore.everyConflictOrdered(List.of(first, second, third), true),
                "each access acquired what the previous one released");
        List<Recorded> withStray = new ArrayList<>(List.of(first, second, stray, third));
        assertFalse(HappensBefore.everyConflictOrdered(withStray, true),
                "the stray read acquired nothing and the write after it did not either");
        assertTrue(HappensBefore.everyConflictOrdered(withStray, false),
                "when reads do not conflict, as on a volatile field, only the writes are judged");
        Recorded strayWrite = onNewThread(() -> { }, true, () -> { });
        assertFalse(HappensBefore.everyConflictOrdered(List.of(first, strayWrite), false),
                "two unordered writes conflict even where reads do not");
    }

    @Test
    @DisplayName("a thread whose thread-locals are cleared keeps its clock")
    void aClearedThreadLocalKeepsTheClock() throws Exception {
        // What a common pool worker does from JDK 24 each time it goes idle and wakes up again, often
        // partway through one parallel stream. A clock started over covered neither the thread's
        // own accesses before the reset nor what it had acquired, so a combine that merged the
        // container it filled reported a race.
        AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                long me = Thread.currentThread().threadId();
                long other = 1L << 40;
                HappensBefore.receive(HappensBefore.Stamp.of(other));
                HappensBefore.handOff();
                HappensBefore.Stamp access = HappensBefore.current();

                java.lang.reflect.Field clocks = HappensBefore.class.getDeclaredField("CLOCKS");
                clocks.setAccessible(true);
                ((ThreadLocal<?>) clocks.get(null)).remove();

                HappensBefore.Stamp published = HappensBefore.handOff();
                assertTrue(published.covers(access),
                        "what the thread publishes after the clear covers its access before it");
                assertTrue(published.countOf(me) >= access.countOf(me), "its count did not start over");
                assertEquals(1, published.countOf(other), "and it still knows what it acquired");
            } catch (Throwable t) { // NOPMD AvoidCatchingThrowable - carried to the test thread
                failure.set(t);
            }
        }, "innocuous");
        worker.start();
        worker.join();
        Throwable thrown = failure.get();
        if (thrown != null) {
            throw new AssertionError(thrown);
        }
    }

    @Test
    @DisplayName("a clock past the cap drops other threads, never its own")
    void theCapKeepsTheOwnEntry() {
        long own = 5L;
        // Ids no thread of this JVM has, so none of them counts as running (#1172).
        long first = 1L << 40;
        HappensBefore.Stamp mine = HappensBefore.Stamp.of(own);
        for (long other = first; other < first + HappensBefore.MAX_ENTRIES + 10; other++) {
            mine = mine.join(HappensBefore.Stamp.of(other), own);
        }
        assertEquals(HappensBefore.MAX_ENTRIES, mine.size(), "the clock is bounded");
        assertEquals(1, mine.countOf(own), "the owner's entry survived although its id is the lowest");
        assertEquals(0, mine.countOf(first), "the lowest foreign id went first");
    }

    @Test
    @DisplayName("a clock past the cap drops ended threads before a running one with a lower id (#1172)")
    void theCapDropsEndedThreadsFirst() throws InterruptedException {
        // A pool thread started early and still working, beside a run's workers started after it
        // and ended: by id alone it went first, and a combine on another pool thread forgot it.
        java.util.concurrent.CountDownLatch released = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        AtomicReference<HappensBefore.@Nullable Stamp> poolStamp = new AtomicReference<>();
        Thread pool = new Thread(() -> {
            poolStamp.set(HappensBefore.handOff());
            released.countDown();
            try {
                done.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "pool");
        pool.start();
        try {
            released.await();
            Object crowd = new Object();
            Thread[] workers = new Thread[HappensBefore.MAX_ENTRIES + 8];
            for (int i = 0; i < workers.length; i++) {
                workers[i] = new Thread(() -> HappensBefore.release(crowd), "worker-" + i);
                workers[i].start();
            }
            for (Thread worker : workers) {
                worker.join();
            }
            HappensBefore.receive(poolStamp.get());
            HappensBefore.acquire(crowd);

            HappensBefore.Stamp mine = HappensBefore.current();
            assertEquals(HappensBefore.MAX_ENTRIES, mine.size(), "the clock is still bounded");
            assertTrue(mine.countOf(pool.threadId()) > 0,
                    "the running thread kept its entry although every ended worker's id is higher");
            assertTrue(mine.countOf(Thread.currentThread().threadId()) > 0, "and so did this one");
        } finally {
            done.countDown();
            pool.join();
        }
    }

    @Test
    @DisplayName("a clock keeps the hand-offs of a run that meets a few hundred threads (#840)")
    void aFewHundredThreadsStayInTheClock() {
        long own = 5L;
        long handedOverBy = 6L;
        HappensBefore.Stamp mine = HappensBefore.Stamp.of(own).join(HappensBefore.Stamp.of(handedOverBy), own);
        for (long other = 1_000L; other < 1_300L; other++) {
            mine = mine.join(HappensBefore.Stamp.of(other), own);
        }
        assertEquals(1, mine.countOf(handedOverBy),
                "300 more threads used to push the thread that handed this one an instance out of "
                        + "its clock, and the hand-off with it");
    }

    @Test
    @DisplayName("ticking a large clock allocates the same as ticking a small one (#840)")
    void aTickCostsTheSameWhateverTheClockSize() {
        se.deversity.asynctest.AllocationBudgets.assumeMeasurable();
        long own = 5L;
        HappensBefore.Stamp mine = HappensBefore.Stamp.of(own);
        for (long other = 1_000L; other < 3_000L; other++) {
            mine = mine.join(HappensBefore.Stamp.of(other), own);
        }
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long me = Thread.currentThread().threadId();
        HappensBefore.Stamp ticked = mine;
        for (int i = 0; i < 1_000; i++) { // warm up, so the measurement sees compiled code
            ticked = ticked.tick(own);
        }
        long before = threads.getThreadAllocatedBytes(me);
        for (int i = 0; i < 1_000; i++) {
            ticked = ticked.tick(own);
        }
        long bytes = threads.getThreadAllocatedBytes(me) - before;

        assertEquals(2_001, ticked.countOf(own), "every tick advanced the own entry");
        assertEquals(1, ticked.countOf(2_999L), "and kept the others");
        assertTrue(bytes < 1_000L * 128,
                "1,000 ticks of a clock that knows 2,001 threads allocated " + bytes + " bytes: a "
                        + "tick copies the whole clock, which a run meeting many threads pays on "
                        + "every release");
    }

    @Test
    @DisplayName("only containers whose contract publishes their elements are edges")
    void publishingContainers() {
        assertTrue(HappensBefore.publishesElements(new java.util.concurrent.LinkedBlockingQueue<>()));
        assertTrue(HappensBefore.publishesElements(new java.util.concurrent.ConcurrentHashMap<>()));
        assertTrue(HappensBefore.publishesElements(new java.util.concurrent.atomic.AtomicReference<>()));
        assertTrue(HappensBefore.publishesElements(
                java.util.Collections.synchronizedMap(new java.util.HashMap<>())));
        assertFalse(HappensBefore.publishesElements(new java.util.ArrayDeque<>()),
                "an ArrayDeque promises nothing about the threads that use it");
        assertFalse(HappensBefore.publishesElements(new java.util.HashMap<>()));
        assertFalse(HappensBefore.publishesElements(null));
    }

    @Test
    @DisplayName("a commons-pool2 GenericObjectPool, shaded or subclassed, publishes what it lends (#1983)")
    void genericObjectPoolsPublishTheirObjects() {
        assertTrue(HappensBefore.publishesElements(
                new com.example.pool2fixture.shaded.org.apache.commons.pool2.impl.GenericObjectPool()));
        assertTrue(HappensBefore.publishesElements(
                new com.example.pool2fixture.shaded.org.apache.commons.pool2.impl.GenericObjectPool.Subclass()),
                "JedisPool reaches GenericObjectPool through a superclass");
        assertTrue(HappensBefore.publishesElements(
                new com.example.pool2fixture.shaded.org.apache.commons.pool2.impl.GenericKeyedObjectPool()),
                "a keyed pool lends through a LinkedBlockingDeque per key (#2121)");
        assertTrue(HappensBefore.publishesElements(
                new com.example.pool2fixture.shaded.org.apache.commons.pool2.impl.SoftReferenceObjectPool()),
                "a soft reference pool lends under its own monitor (#2121)");
        assertTrue(HappensBefore.publishesElements(
                new com.example.pool2fixture.shaded.org.apache.tomcat.dbcp.pool2.impl.GenericObjectPool()),
                "Tomcat's repackaged copy, org.apache.tomcat.dbcp.pool2, is the same pool (#2140)");
        assertFalse(HappensBefore.publishesElements(new com.example.pool2fixture.mypool2.impl.GenericObjectPool()),
                "a package that only ends in pool2 is no pool2 copy: the tail starts at a package boundary");
        assertFalse(HappensBefore.publishesElements(new Object()),
                "a class that is no pool and no java.util.concurrent type orders nothing");
    }
    /**
     * A guarded store of {@code mail} into {@code owner}'s field under {@code storeLock}, then on a
     * second thread a load of {@code loadedOwner}'s field under {@code loadLock} returning
     * {@code loaded}: whether the writer's access before the store is ordered before the reader's
     * access after the load (#1247).
     */
    private static boolean guardedHandOff(Object owner, Object storeLock, boolean sharedStore,
                                          Object mail, Object loadedOwner,
                                          @Nullable Object loadLock, Object loaded)
            throws InterruptedException {
        Recorded writer = onNewThread(() -> { }, true, () -> {
            HeldLocks.acquired(storeLock, sharedStore);
            HappensBefore.releaseGuarded(owner, "com.example.Box.mail", mail);
            HeldLocks.released(storeLock, sharedStore);
        });
        Recorded reader = onNewThread(() -> {
            HeldLocks.acquired(loadLock);
            HappensBefore.acquireGuarded(loadedOwner, "com.example.Box.mail", loaded);
            HeldLocks.released(loadLock);
        }, false, () -> { });
        return ordered(writer, reader);
    }

    /**
     * #1814, Netty's listener list: one thread loads {@code list} from the promise's field under
     * {@code lock} and writes to it, before or after letting go of the lock. Then another thread
     * loads the same list under the same lock and, when {@code take}, stores {@code null} over it.
     * {@return whether the first thread's write is ordered before the second thread's access after
     * that}
     */
    private static boolean usedThenTaken(boolean writeUnderTheLock, boolean take)
            throws InterruptedException {
        Object promise = new Object();
        Object lock = new Object();
        Object list = new Object();
        String field = "com.example.Promise.listeners";
        Recorded adder = writeUnderTheLock
                ? onNewThread(() -> {
                    HeldLocks.acquired(lock);
                    HappensBefore.noteGuardedUse(promise, field, list);
                }, true, () -> HeldLocks.released(lock))
                : onNewThread(() -> {
                    HeldLocks.acquired(lock);
                    HappensBefore.noteGuardedUse(promise, field, list);
                    HeldLocks.released(lock);
                }, true, () -> { });
        Recorded notifier = onNewThread(() -> {
            HeldLocks.acquired(lock);
            HappensBefore.acquireGuarded(promise, field, list);
            HappensBefore.noteGuardedUse(promise, field, list);
            if (take) {
                HappensBefore.takeGuarded(promise, field, null);
            }
            HeldLocks.released(lock);
        }, false, () -> { });
        return ordered(adder, notifier);
    }

    @Test
    @DisplayName("a lock with many guarded fields still finds each field's release (#1973)")
    void aLockWithManyGuardedFieldsFindsEachRelease() throws InterruptedException {
        Object lock = new Object();
        Object box = new Object();
        int count = 20;
        Object[] mail = new Object[count + 1];
        for (int i = 0; i <= count; i++) {
            mail[i] = new Object();
        }
        Recorded writer = onNewThread(() -> { }, true, () -> {
            HeldLocks.acquired(lock);
            for (int i = 0; i < count; i++) {
                HappensBefore.releaseGuarded(box, "com.example.Box.f" + i, mail[i]);
            }
            HeldLocks.released(lock);
        });

        assertTrue(ordered(writer, guardedLoad(lock, box, "com.example.Box.f0", mail[0])),
                "the oldest field, found at the end of the list");
        assertTrue(ordered(writer, guardedLoad(lock, box, "Box.f7", mail[7])),
                "a field named by a shorter suffix, as the walk accepts it");
        assertTrue(ordered(writer, guardedLoad(lock, box, "com.example.Box.f19", mail[19])),
                "the newest field");
        assertFalse(ordered(writer, guardedLoad(lock, box, "com.example.Box.never", mail[3])),
                "a field nobody stored publishes nothing");

        Recorded later = onNewThread(() -> { }, true, () -> {
            HeldLocks.acquired(lock);
            HappensBefore.releaseGuarded(box, "com.example.Box.late", mail[count]);
            HeldLocks.released(lock);
        });
        assertTrue(ordered(later, guardedLoad(lock, box, "com.example.Box.late", mail[count])),
                "a field first stored after the lock's fields were indexed");
        assertTrue(ordered(writer, guardedLoad(lock, box, "com.example.Box.f3", mail[3])),
                "an indexed field, with a newer one in front of the index");
    }

    /** A new thread's guarded load of {@code field} under {@code lock} returning {@code loaded}. */
    private static Recorded guardedLoad(Object lock, Object owner, String field, Object loaded)
            throws InterruptedException {
        return onNewThread(() -> {
            HeldLocks.acquired(lock);
            HappensBefore.acquireGuarded(owner, field, loaded);
            HeldLocks.released(lock);
        }, false, () -> { });
    }

    @Test
    @DisplayName("an object taken under a lock comes after its store, however many were stored since, and after none of those (#1753)")
    void anObjectStoredLongAgoStillOrdersItsTaker() throws InterruptedException {
        Object lock = new Object();
        Object queue = new Object();
        String field = "com.example.Queue.item";
        Object first = new Object();
        List<Object> since = new ArrayList<>(); // held, as the release names what it stored weakly
        for (int i = 0; i < 50; i++) {
            since.add(new Object());
        }
        Recorded storer = onNewThread(() -> { }, true, () -> {
            HeldLocks.acquired(lock);
            HappensBefore.releaseGuarded(queue, field, first);
            HeldLocks.released(lock);
        });
        Recorded later = onNewThread(() -> { }, true, () -> {
            HeldLocks.acquired(lock);
            since.forEach(item -> HappensBefore.releaseGuarded(queue, field, item));
            HeldLocks.released(lock);
        });

        Recorded taker = guardedLoad(lock, queue, field, first);
        assertTrue(ordered(storer, taker), "its release left the window of the latest ones");
        assertFalse(ordered(later, taker), "the object says nothing of what was stored after it");
        assertFalse(ordered(storer, guardedLoad(lock, queue, field, new Object())), "nobody stored this one");
        assertEquals(50, since.size());
    }

    @Test
    @DisplayName("a thread that merged a release already still merges a later one (#1973)")
    void aRepeatedGuardedAcquireStillTakesALaterRelease() throws InterruptedException {
        Object box = new Object();
        Object lock = new Object();
        Object mail = new Object();
        String field = "com.example.Box.mail";
        Step release = () -> {
            HeldLocks.acquired(lock);
            HappensBefore.releaseGuarded(box, field, mail);
            HeldLocks.released(lock);
        };
        Runnable acquire = () -> {
            HeldLocks.acquired(lock);
            HappensBefore.acquireGuarded(box, field, mail);
            HeldLocks.released(lock);
        };
        onNewThread(() -> { }, true, release);
        CountDownLatch merged = new CountDownLatch(1);
        CountDownLatch releasedAgain = new CountDownLatch(1);
        AtomicReference<Recorded> afterSecond = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            // The same release twice: the second merge is the one the cache skips.
            acquire.run();
            acquire.run();
            merged.countDown();
            try {
                releasedAgain.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            acquire.run();
            afterSecond.set(stampHere(false));
        });
        reader.start();
        merged.await();
        Recorded second = onNewThread(() -> { }, true, release);
        releasedAgain.countDown();
        reader.join();

        assertTrue(ordered(second, afterSecond.get()),
                "the second writer's release is a new stamp, which a thread that merged the first "
                        + "one must still take");
    }

    @Test
    @DisplayName("a take out of a field orders every use of the object under the same lock (#1814)")
    void aTakeOrdersEveryUseUnderTheLock() throws InterruptedException {
        assertTrue(usedThenTaken(true, true),
                "the adder found the list in the field, and the take emptied it, so the add came first");
    }

    @Test
    @DisplayName("a load that leaves the object in its field orders nothing (#1814)")
    void aLoadWithoutATakeOrdersNothing() throws InterruptedException {
        assertFalse(usedThenTaken(true, false),
                "the list is still in the field, so another add may follow this load");
    }

    @Test
    @DisplayName("a write after the lock was let go is not published by the lock (#1814)")
    void aWriteAfterTheLockIsNotPublished() throws InterruptedException {
        assertFalse(usedThenTaken(false, true),
                "the write came after the adder let go, so the take says nothing about it");
    }

    @Test
    @DisplayName("an object stored and loaded under one lock orders the store before the load (#1247)")
    void aGuardedHandOffOrders() throws InterruptedException {
        Object box = new Object();
        Object lock = new Object();
        Object mail = new Object();

        assertTrue(guardedHandOff(box, lock, false, mail, box, lock, mail),
                "the reader loaded, under the lock the writer stored it under, the very object "
                        + "the writer stored");
    }

    @Test
    @DisplayName("the same load under another lock, or none, orders nothing")
    void aGuardedHandOffNeedsTheSameLock() throws InterruptedException {
        Object box = new Object();
        Object lock = new Object();
        Object mail = new Object();

        assertFalse(guardedHandOff(box, lock, false, mail, box, new Object(), mail),
                "the writer never held the reader's lock");
        assertFalse(guardedHandOff(box, lock, false, mail, box, null, mail),
                "a load under no lock is the racy read itself");
    }

    @Test
    @DisplayName("a store under a read lock publishes nothing")
    void aSharedStoreIsNoHandOff() throws InterruptedException {
        Object box = new Object();
        Object lock = new Object();
        Object mail = new Object();

        assertFalse(guardedHandOff(box, lock, true, mail, box, lock, mail),
                "a read lock excludes no other holder of it, so the store's section precedes nothing");
    }

    @Test
    @DisplayName("another object, or the same object through another owner, takes nothing")
    void aGuardedHandOffIsOfOneObjectThroughOneOwner() throws InterruptedException {
        Object box = new Object();
        Object lock = new Object();
        Object mail = new Object();

        assertFalse(guardedHandOff(box, lock, false, mail, box, lock, new Object()),
                "the reader loaded an object the writer did not store");
        assertFalse(guardedHandOff(box, lock, false, mail, new Object(), lock, mail),
                "the reader loaded the field of another owner, which this store did not write");
    }

    @Test
    @DisplayName("a phaser its last party terminates by deregistering still orders that party before an awaitAdvance (#1499)")
    void aPhaserTerminatedByItsLastDeregistrationOrdersItsArrival() throws InterruptedException {
        java.util.concurrent.Phaser phaser = new java.util.concurrent.Phaser(1);
        Recorded worker = onNewThread(() -> { }, true,
                () -> se.deversity.asynctest.AgentConcurrencyUtilHooks.arriveAndDeregister(phaser));
        int[] returned = new int[1];
        Recorded waiter = onNewThread(
                () -> returned[0] = se.deversity.asynctest.AgentConcurrencyUtilHooks.awaitAdvance(phaser, 0),
                false, () -> { });

        assertTrue(returned[0] < 0 && (returned[0] & Integer.MAX_VALUE) == 1,
                "premise: the phase completed and the phaser terminated, so the phase returned is the"
                        + " next one with the termination bit set, was " + returned[0]);
        assertTrue(ordered(worker, waiter),
                "phase 0 completed: every arrival in it happened before awaitAdvance(0) returned");
    }

    @Test
    @DisplayName("a phaser terminated by onAdvance orders the arrivals of its last phase (#1499)")
    void aPhaserTerminatedByOnAdvanceOrdersItsLastPhase() throws InterruptedException {
        java.util.concurrent.Phaser phaser = new java.util.concurrent.Phaser(2) {
            @Override
            protected boolean onAdvance(int phase, int registeredParties) {
                return true; // one phase only
            }
        };
        AtomicReference<Recorded> writer = new AtomicReference<>();
        AtomicReference<Recorded> reader = new AtomicReference<>();
        int[] returned = new int[1];
        // The reader arrives first and waits: only a waiting party is returned the terminated
        // phase; the last to arrive gets the next phase as a plain number, and already acquired.
        Thread second = new Thread(() -> {
            returned[0] = se.deversity.asynctest.AgentConcurrencyUtilHooks.arriveAndAwaitAdvance(phaser);
            reader.set(stampHere(false));
        });
        second.start();
        while (phaser.getArrivedParties() < 1) {
            Thread.onSpinWait();
        }
        Thread first = new Thread(() -> {
            writer.set(stampHere(true));
            se.deversity.asynctest.AgentConcurrencyUtilHooks.arriveAndAwaitAdvance(phaser);
        });
        first.start();
        first.join();
        second.join();

        assertTrue(returned[0] < 0, "premise: the waiting party sees the terminated phase, was " + returned[0]);
        assertTrue(ordered(writer.get(), reader.get()),
                "the phase completed before it terminated, so the arrival before it is ordered");
    }

    @Test
    @DisplayName("a phaser forced to terminate mid-phase orders nothing")
    void aPhaserForcedToTerminateMidPhaseOrdersNothing() throws InterruptedException {
        java.util.concurrent.Phaser phaser = new java.util.concurrent.Phaser(2);
        Recorded worker = onNewThread(() -> { }, true,
                () -> se.deversity.asynctest.AgentConcurrencyUtilHooks.arrive(phaser));
        phaser.forceTermination();
        int[] returned = new int[1];
        Recorded waiter = onNewThread(
                () -> returned[0] = se.deversity.asynctest.AgentConcurrencyUtilHooks.awaitAdvance(phaser, 0),
                false, () -> { });

        assertTrue(returned[0] < 0 && (returned[0] & Integer.MAX_VALUE) == 0,
                "premise: terminated in phase 0 without completing it, was " + returned[0]);
        assertFalse(ordered(worker, waiter),
                "phase 0 never completed, so the other party's arrival never happened: nothing waited");
    }

    @Test
    @DisplayName("covers agrees with a per-thread comparison of counts on random stamps (#1643)")
    void coversAgreesWithAPerThreadComparisonOnRandomStamps() {
        java.util.Random random = new java.util.Random(1643);
        List<HappensBefore.Stamp> stamps = new ArrayList<>();
        for (long thread = 1; thread <= 6; thread++) {
            stamps.add(HappensBefore.Stamp.of(thread));
        }
        for (int step = 0; step < 2_000; step++) {
            HappensBefore.Stamp a = stamps.get(random.nextInt(stamps.size()));
            HappensBefore.Stamp b = stamps.get(random.nextInt(stamps.size()));
            stamps.add(random.nextBoolean() ? a.tick(1 + random.nextInt(8)) : a.join(b, Long.MIN_VALUE));
        }
        int covering = 0;
        for (int i = 0; i < 20_000; i++) {
            HappensBefore.Stamp a = stamps.get(random.nextInt(stamps.size()));
            HappensBefore.Stamp b = stamps.get(random.nextInt(stamps.size()));
            boolean expected = true;
            for (long thread = 1; thread <= 8; thread++) {
                if (b.countOf(thread) > a.countOf(thread)) {
                    expected = false;
                }
            }
            assertEquals(expected, a.covers(b), "covers(" + i + ")");
            if (expected) {
                covering++;
            }
        }
        assertTrue(covering > 1_000 && covering < 19_000,
                "premise: both answers are well represented, was " + covering + " of 20000 covering");
    }

    @Test
    @DisplayName("an array element's release reaches a read of that element and of no other (#1848)")
    void anElementClockIsPerElement() throws InterruptedException {
        Object array = new Object();
        Recorded writer = onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(array, "5"));
        Recorded sameElement = onNewThread(() -> HappensBefore.acquireVolatile(array, "5"), false, () -> { });
        Recorded otherElement = onNewThread(() -> HappensBefore.acquireVolatile(array, "6"), false, () -> { });

        assertTrue(ordered(writer, sameElement), "the read of element 5 sees the write to element 5");
        assertFalse(ordered(writer, otherElement), "element 6 was never written, so its read sees nothing");
    }

    @Test
    @DisplayName("recording every element of a large array takes time in proportion to its size (#1848)")
    void aLargeArrayIsRecordedInLinearTime() {
        Object array = new Object();
        int elements = 100_000;
        // Kept as a list, each element's clock was found by walking every element before it:
        // 80,000 elements took 77 s. In proportion to the size, this is milliseconds.
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> {
            for (int i = 0; i < elements; i++) {
                String element = Integer.toString(i);
                HappensBefore.releaseVolatile(array, element);
                HappensBefore.acquireVolatile(array, element);
            }
        });
    }

    @Test
    @DisplayName("a field every round's fresh workers pass along remembers one round's workers, not every body (#1857)")
    void aSharedClockForgetsTheWorkersOfFinishedRounds() throws Throwable {
        Object hub = new Object();
        int threads = 8;
        int rounds = 60;
        se.deversity.asynctest.AsyncTestRunner.run(se.deversity.asynctest.AsyncTestConfig.builder()
                .threads(threads).invocations(rounds).useVirtualThreads(true)
                .includes(new se.deversity.asynctest.DetectorType[] {
                        se.deversity.asynctest.DetectorType.RACE_CONDITIONS})
                .timeoutMs(60_000).licenseMockMode(true).build(), () -> {
            HappensBefore.acquireVolatile(hub, "Hub.value");
            HappensBefore.releaseVolatile(hub, "Hub.value");
        });
        java.util.concurrent.atomic.AtomicInteger size = new java.util.concurrent.atomic.AtomicInteger();
        Thread reader = new Thread(() -> {
            HappensBefore.acquireVolatile(hub, "Hub.value");
            size.set(HappensBefore.current().size());
        });
        reader.start();
        reader.join();
        // Every body runs on a fresh virtual thread, so the field's clock used to gain an entry
        // per body ever run: 480 here, and an OutOfMemoryError on a long run with many objects.
        assertTrue(size.get() <= 4 * threads, "the reader's clock knows " + size.get()
                + " threads; one round has " + threads + " workers");
    }

    @Test
    @DisplayName("a merge that learns something new leaves a retired worker's entry out and keeps the rest (#1857)")
    void aMergeLeavesRetiredWorkersOut() throws InterruptedException {
        Object hub = new Object();
        AtomicReference<Thread> first = new AtomicReference<>();
        Recorded firstWrite = onNewThread(() -> first.set(Thread.currentThread()), true,
                () -> HappensBefore.releaseVolatile(hub, "Hub.value"));
        Recorded secondWrite = onNewThread(() -> HappensBefore.acquireVolatile(hub, "Hub.value"), true,
                () -> HappensBefore.releaseVolatile(hub, "Hub.value"));
        long retired = first.get().threadId();
        HappensBefore.retire(retired);
        try {
            java.util.concurrent.atomic.AtomicInteger size = new java.util.concurrent.atomic.AtomicInteger();
            Recorded read = onNewThread(() -> HappensBefore.acquireVolatile(hub, "Hub.value"), false,
                    () -> size.set(HappensBefore.current().size()));

            assertTrue(ordered(secondWrite, read), "the running round's edges are all kept");
            assertEquals(2, size.get(), "the reader and the second writer; the retired first writer is left out");
            assertTrue(ordered(firstWrite, secondWrite), "a stamp built before the retirement keeps its entries");
        } finally {
            HappensBefore.unretire(retired);
        }
    }

    @Test
    @DisplayName("between doublings, retiring a round's threads allocates nothing, however many came before (#2136)")
    void retiringCostsTheSameLateInALongRun() {
        se.deversity.asynctest.AllocationBudgets.assumeMeasurable(); // PIT's shared JVM measures no budget (#951)
        long base = 1L << 50; // far above any real thread id, so no stamp in this JVM holds one
        long[] earlier = new long[20_000];
        for (int i = 0; i < earlier.length; i++) {
            earlier[i] = base + i;
        }
        long[][] rounds = new long[1_000][4];
        for (int r = 0; r < rounds.length; r++) {
            for (int t = 0; t < 4; t++) {
                rounds[r][t] = base + earlier.length + 4L * r + t;
            }
        }
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        assertTrue(threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled(),
                "this JVM does not measure allocation, so the assertion below would pass by measuring nothing");
        HappensBefore.retire(earlier);
        try {
            long start = threads.getCurrentThreadAllocatedBytes();
            for (long[] round : rounds) {
                HappensBefore.retire(round);
            }
            long perRound = (threads.getCurrentThreadAllocatedBytes() - start) / rounds.length;
            // A copy of the whole set per round cost 8 bytes per id ever retired: about 176,000 here,
            // and past invariant 15's 80,000-byte budget near round 2,500 of a virtual-thread run.
            assertTrue(perRound < 512, "retiring 4 threads after 20,000 allocated " + perRound + " bytes");
        } finally {
            HappensBefore.unretire(earlier);
            for (long[] round : rounds) {
                HappensBefore.unretire(round);
            }
        }
    }

    @Test
    @DisplayName("retiring a long run's threads round by round costs a bounded amount per id overall (#2136)")
    void retiringALongRunCostsABoundedAmountPerId() {
        se.deversity.asynctest.AllocationBudgets.assumeMeasurable(); // PIT's shared JVM measures no budget (#951)
        long base = 1L << 52;
        long[][] rounds = new long[6_250][4];
        for (int r = 0; r < rounds.length; r++) {
            for (int t = 0; t < 4; t++) {
                rounds[r][t] = base + 4L * r + t;
            }
        }
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        assertTrue(threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled(),
                "this JVM does not measure allocation, so the assertion below would pass by measuring nothing");
        long start = threads.getCurrentThreadAllocatedBytes();
        try {
            for (long[] round : rounds) {
                HappensBefore.retire(round);
            }
            long perId = (threads.getCurrentThreadAllocatedBytes() - start) / (4L * rounds.length);
            // Doubling costs every set it ever built, about 2 x 8 bytes per slot of the last one: 42
            // per id here. A copy per round cost about 25,000 per id at this length.
            assertTrue(perId < 128, "25,000 ids retired 4 at a time allocated " + perId + " bytes per id");
        } finally {
            for (long[] round : rounds) {
                HappensBefore.unretire(round);
            }
        }
    }

    @Test
    @DisplayName("unretire forgets the threads it names and keeps every other retirement (#2136)")
    void unretireForgetsOnlyWhatItNames() throws InterruptedException {
        Object hub = new Object();
        AtomicReference<Thread> first = new AtomicReference<>();
        onNewThread(() -> first.set(Thread.currentThread()), true,
                () -> HappensBefore.releaseVolatile(hub, "Hub.value"));
        onNewThread(() -> HappensBefore.acquireVolatile(hub, "Hub.value"), true,
                () -> HappensBefore.releaseVolatile(hub, "Hub.value"));
        long retired = first.get().threadId();
        long[] others = new long[5_000];
        for (int i = 0; i < others.length; i++) {
            others[i] = (1L << 51) + i;
        }
        java.util.concurrent.atomic.AtomicInteger size = new java.util.concurrent.atomic.AtomicInteger();
        // The real id first, so the 5,000 after it make the set double several times around it.
        HappensBefore.retire(retired);
        HappensBefore.retire(others);
        try {
            HappensBefore.unretire(others);
            onNewThread(() -> HappensBefore.acquireVolatile(hub, "Hub.value"), false,
                    () -> size.set(HappensBefore.current().size()));
            assertEquals(2, size.get(), "the first writer is still retired after 5,000 other ids came and went");
        } finally {
            HappensBefore.unretire(retired);
        }
        onNewThread(() -> HappensBefore.acquireVolatile(hub, "Hub.value"), false,
                () -> size.set(HappensBefore.current().size()));
        assertEquals(3, size.get(), "once unretired, the first writer's entry is merged in again");
    }

    /** A pool subclass that lends its own way, as the agent test's {@code SharingPool} does. */
    static final class OverridingPool
            extends com.example.pool2fixture.shaded.org.apache.commons.pool2.impl.GenericObjectPool {
        public Object borrowObject() {
            return this;
        }
    }

    @Test
    @DisplayName("a pool reached through an interface is confirmed only when no class overrides the lending (#2121)")
    void onlyAPoolThatLendsAsThePoolIsConfirmed() {
        assertTrue(HappensBefore.lendsAsAPool(
                new com.example.pool2fixture.shaded.org.apache.commons.pool2.impl.GenericObjectPool()));
        assertTrue(HappensBefore.lendsAsAPool(
                new com.example.pool2fixture.shaded.org.apache.commons.pool2.impl.GenericObjectPool.Subclass()),
                "a subclass that overrides nothing lends as the pool does");
        assertFalse(HappensBefore.lendsAsAPool(new OverridingPool()),
                "an override of borrowObject may lend without the pool's lock");
        assertTrue(HappensBefore.publishesElements(new OverridingPool()),
                "publishesElements still trusts the class, for the calls the weaver checked by name");
        assertFalse(HappensBefore.lendsAsAPool(new java.util.ArrayDeque<>()), "no pool at all");
        assertFalse(HappensBefore.lendsAsAPool(null));
    }

    @Test
    @DisplayName("two names of one field share the simple-name hash a lock's field list rejects by (#2056)")
    void namesOfOneFieldShareTheirSimpleNameHash() {
        String[][] sameField = {
            {"com.example.Sub.ready", "com.example.Sub.ready"},
            {"com.example.Sub.ready", "Sub.ready"},
            {"com.example.Sub.ready", "ready"},
            {"ready", "ready"},
        };
        for (String[] pair : sameField) {
            assertTrue(HappensBefore.sameField(pair[0], pair[1]), pair[0] + " and " + pair[1]);
            assertEquals(HappensBefore.simpleNameHash(pair[0]), HappensBefore.simpleNameHash(pair[1]),
                    "a differing hash must never reject a name sameField accepts: " + pair[0] + ", " + pair[1]);
        }
        assertFalse(HappensBefore.sameField("com.example.Sub.ready", "com.example.Base.ready"),
                "a shadowed field is another field (#813), whatever its hash");
        assertTrue(HappensBefore.simpleNameHash("com.example.Sub.ready")
                        != HappensBefore.simpleNameHash("com.example.Sub.closed"),
                "and fields of different names reject each other by the hash alone");
    }

    @Test
    @DisplayName("a swap of an object for itself does not wait for its own thread")
    void aSwapDoesNotWaitForItself() {
        Object same = new Object();
        // A wait lasts a millisecond, so waiting would take 5 s.
        assertTimeout(Duration.ofSeconds(4), () -> {
            for (int slot = 0; slot < 5000; slot++) {
                Object owner = new Object();
                HappensBefore.swapping(owner, "value", same);
                HappensBefore.acquireVolatileReference(owner, "value", same, null);
                HappensBefore.swapEnded();
            }
        });
    }

    @Test
    @DisplayName("a stalled swap is found however often another value was stored since it was announced")
    void aStalledSwapIsFoundBehindRepeats() throws InterruptedException {
        Object lock = new Object();
        onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(lock, "value", 0L)); // let go of once before
        onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(lock, "value", 1L));
        CountDownLatch swapped = new CountDownLatch(1);
        CountDownLatch over = new CountDownLatch(1);
        AtomicReference<Recorded> holder = new AtomicReference<>();
        Thread stalled = new Thread(() -> {
            Object before = HappensBefore.releasedSoFar(lock, "value");
            holder.set(stampHere(true));
            HappensBefore.swappingValue(lock, "value", 0L, before);
            swapped.countDown(); // it has stored the 0, and does not get to release it
            try {
                over.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            HappensBefore.swapEnded();
        });
        stalled.start();
        try {
            swapped.await();
            for (int i = 0; i < 3; i++) {
                onNewThread(() -> { }, true, () -> HappensBefore.releaseVolatile(lock, "value", 1L));
            }
            Recorded took = onNewThread(() -> HappensBefore.acquireVolatile(lock, "value", 0L), false, () -> { });

            assertTrue(ordered(holder.get(), took), "no other store of the 0 was released since: this one is what it read");
        } finally {
            over.countDown();
            stalled.join();
        }
    }

    @Test
    @DisplayName("a read of a value that a thread keeps trying to store, in vain, waits for one attempt at most")
    void aThreadThatKeepsFailingHoldsNobodyUp() throws InterruptedException {
        Object slot = new Object();
        AtomicBoolean stop = new AtomicBoolean();
        CountDownLatch started = new CountDownLatch(1);
        Thread failing = new Thread(() -> {
            while (!stop.get()) {
                HappensBefore.swappingValue(slot, "value", 1, null);
                started.countDown();
                Thread.onSpinWait();
                HappensBefore.swapEnded();
            }
        });
        failing.start();
        try {
            started.await();
            // Waiting for a moment without any attempt could take up to a millisecond per read, 20 s in all.
            assertTimeout(Duration.ofSeconds(15), () -> {
                for (int read = 0; read < 20_000; read++) {
                    HappensBefore.acquireVolatile(slot, "value", 1);
                }
            });
        } finally {
            stop.set(true);
            failing.join();
        }
    }

    /** One worker that dropped every collected key at once stood still for half a second (#2370). */
    @Test
    @DisplayName("one call drops a bounded number of collected keys, and the calls after it drop the rest")
    void collectedKeysAreDroppedSomeAtATime() {
        ReferenceQueue<Object> collected = new ReferenceQueue<>();
        Map<IdentityKey.Weak, String> clocks = new HashMap<>();
        int keys = 2 * HappensBefore.DROPPED_PER_CALL + 1;
        for (int i = 0; i < keys; i++) {
            IdentityKey.Weak key = new IdentityKey.Weak(new Object(), collected);
            clocks.put(key, "clock " + i);
            key.enqueue();
        }
        HappensBefore.dropCollected(collected, clocks);
        assertEquals(keys - HappensBefore.DROPPED_PER_CALL, clocks.size());
        HappensBefore.dropCollected(collected, clocks);
        HappensBefore.dropCollected(collected, clocks);
        assertEquals(Map.of(), clocks);
        HappensBefore.dropCollected(collected, clocks);
    }
}
