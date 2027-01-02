package se.deversity.asynctest;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.AtomicStampedReference;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.RaceConditionDetector;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An object stored by a woven {@code compareAndSet} and read by a woven {@code get} is ordered,
 * however soon after the swap the get runs (#1328).
 *
 * <p>The hooks release a successful swap after it, because a failed one must publish nothing and
 * a volatile field's release cannot be withdrawn (#742). A get that returned the value in the
 * instant between the swap and its release found nothing to take, and the reader's use of the
 * object read as racing the writer's initialisation of it.
 */
@IsolatedJvm("measures allocation or used heap, which the classes that ran before it change")
class SwapPublicationWindowTest {

    static final class Box {
        int value;
    }

    /**
     * A drain for the offer each swap publishes: with none the ring fills after about 8,000
     * rounds in this class, and every later swap waits out the ring's give-up second.
     */
    @BeforeEach
    void drainTelemetry() {
        TelemetryRegistry.start();
    }

    @AfterEach
    void stopTheDrain() {
        TelemetryRegistry.stop();
    }

    /** A reference slot of one kind: a swap from empty, and a read. */
    private interface Slot {

        boolean swapIn(Object box);

        Object read();
    }

    private static Slot atomicReference() {
        AtomicReference<Object> slot = new AtomicReference<>();
        return new Slot() {
            @Override
            public boolean swapIn(Object box) {
                return TelemetryRegistry.compareAndSetAtomicReference(slot, null, box);
            }

            @Override
            public Object read() {
                return TelemetryRegistry.getAtomicReference(slot);
            }
        };
    }

    /** An {@code AtomicReference} whose swap from empty is {@code swap}; read with a get. */
    private static Supplier<Slot> atomicReferenceSwappedBy(
            java.util.function.BiPredicate<AtomicReference<Object>, Object> swap) {
        return () -> {
            AtomicReference<Object> slot = new AtomicReference<>();
            return new Slot() {
                @Override
                public boolean swapIn(Object box) {
                    return swap.test(slot, box);
                }

                @Override
                public Object read() {
                    return TelemetryRegistry.getAtomicReference(slot);
                }
            };
        };
    }

    private static Slot atomicReferenceArray() {
        AtomicReferenceArray<Object> slots = new AtomicReferenceArray<>(4);
        return new Slot() {
            @Override
            public boolean swapIn(Object box) {
                return TelemetryRegistry.compareAndSetReferenceArray(slots, 2, null, box);
            }

            @Override
            public Object read() {
                return TelemetryRegistry.getReferenceArray(slots, 2);
            }
        };
    }

    private static Slot atomicStampedReference() {
        AtomicStampedReference<Object> slot = new AtomicStampedReference<>(null, 0);
        return new Slot() {
            @Override
            public boolean swapIn(Object box) {
                return TelemetryRegistry.compareAndSetStampedReference(slot, null, box, 0, 1);
            }

            @Override
            public Object read() {
                return TelemetryRegistry.getReferenceStampedReference(slot);
            }
        };
    }

    /** Rounds per case: enough for a reader spinning on the slot to land in the window often. */
    private static final int ROUNDS = 2_000;

    /**
     * One round: the writer initialises a box and swaps it into the slot, the reader spins on the
     * slot and uses the box the moment a read returns it. {@return whether that was reported}
     */
    private static boolean lazyInitialisationReported(Slot slot) throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        Thread reader = new Thread(() -> {
            Object got;
            while ((got = slot.read()) == null) {
                Thread.onSpinWait();
            }
            Box box = (Box) got;
            detector.recordFieldRead(box, "value");
            box.value++;
            detector.recordFieldWrite(box, "value");
        });
        Thread writer = new Thread(() -> {
            Box box = new Box();
            box.value = 1;
            detector.recordFieldWrite(box, "value");
            slot.swapIn(box);
        });
        reader.start();
        writer.start();
        reader.join();
        writer.join();
        return detector.analyzeRaceConditions().hasIssues();
    }

    private static int roundsReported(Supplier<Slot> kind) throws InterruptedException {
        int reported = 0;
        for (int round = 0; round < ROUNDS; round++) {
            if (lazyInitialisationReported(kind.get())) {
                reported++;
            }
        }
        return reported;
    }

    private static final String ORDERED = "The writer initialised the box and only then swapped it "
            + "in; the reader reached it through a read that returned it. A volatile write and the "
            + "read that saw it order the two, whether the read ran a second or a nanosecond after "
            + "the swap. Rounds reported, of " + ROUNDS;

    @Test
    @DisplayName("an AtomicReference get right after the compareAndSet that stored its value is ordered after it")
    void aGetRightAfterTheSwapIsOrdered() throws InterruptedException {
        assertEquals(0, roundsReported(SwapPublicationWindowTest::atomicReference), ORDERED);
    }

    @Test
    @DisplayName("so is an AtomicReferenceArray element's, a slot named by its index")
    void anArrayElementReadRightAfterTheSwapIsOrdered() throws InterruptedException {
        assertEquals(0, roundsReported(SwapPublicationWindowTest::atomicReferenceArray), ORDERED);
    }

    @Test
    @DisplayName("and an AtomicStampedReference's")
    void aStampedReadRightAfterTheSwapIsOrdered() throws InterruptedException {
        assertEquals(0, roundsReported(SwapPublicationWindowTest::atomicStampedReference), ORDERED);
    }

    @Test
    @DisplayName("an object stored by updateAndGet or getAndUpdate is published to the get that returns it (#1334)")
    void anUpdateFormPublishesWhatItStores() throws InterruptedException {
        assertEquals(0, roundsReported(atomicReferenceSwappedBy((slot, box) ->
                TelemetryRegistry.updateAndGetAtomicReference(slot, old -> old == null ? box : old) == box)),
                ORDERED);
        assertEquals(0, roundsReported(atomicReferenceSwappedBy((slot, box) ->
                TelemetryRegistry.getAndUpdateAtomicReference(slot, old -> old == null ? box : old) == null)),
                ORDERED);
    }

    @Test
    @DisplayName("so is one stored by accumulateAndGet or getAndAccumulate (#1334)")
    void anAccumulateFormPublishesWhatItStores() throws InterruptedException {
        assertEquals(0, roundsReported(atomicReferenceSwappedBy((slot, box) ->
                TelemetryRegistry.accumulateAndGetAtomicReference(slot, box,
                        (old, mine) -> old == null ? mine : old) == box)), ORDERED);
        assertEquals(0, roundsReported(atomicReferenceSwappedBy((slot, box) ->
                TelemetryRegistry.getAndAccumulateAtomicReference(slot, box,
                        (old, mine) -> old == null ? mine : old) == null)), ORDERED);
    }

    @Test
    @DisplayName("and one stored by compareAndExchange or weakCompareAndSetVolatile (#1334)")
    void anExchangeOrAWeakVolatileSwapPublishesWhatItStores() throws InterruptedException {
        assertEquals(0, roundsReported(atomicReferenceSwappedBy((slot, box) ->
                TelemetryRegistry.compareAndExchangeAtomicReference(slot, null, box) == null)), ORDERED);
        assertEquals(0, roundsReported(atomicReferenceSwappedBy((slot, box) ->
                TelemetryRegistry.weakCompareAndSetVolatileAtomicReference(slot, null, box))), ORDERED);
    }

    @Test
    @DisplayName("and one stored by a release swap, weak or exchange (#1336)")
    void aReleaseSwapPublishesWhatItStores() throws InterruptedException {
        assertEquals(0, roundsReported(atomicReferenceSwappedBy((slot, box) ->
                TelemetryRegistry.weakCompareAndSetReleaseAtomicReference(slot, null, box))), ORDERED);
        assertEquals(0, roundsReported(atomicReferenceSwappedBy((slot, box) ->
                TelemetryRegistry.compareAndExchangeReleaseAtomicReference(slot, null, box) == null)), ORDERED);
    }

    @Test
    @DisplayName("an exchange that lost publishes nothing, and returns what the slot held")
    void aLostExchangePublishesNothing() throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        Object held = new Object();
        AtomicReference<Object> slot = new AtomicReference<>(held);
        AtomicReference<Object> witness = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            box.value = 1;
            detector.recordFieldWrite(box, "value");
            witness.set(TelemetryRegistry.compareAndExchangeAtomicReference(slot, null, box));
        });
        writer.start();
        writer.join(); // unwoven here, so it orders nothing as far as the model knows
        Thread reader = new Thread(() -> {
            TelemetryRegistry.getAtomicReference(slot);
            detector.recordFieldRead(box, "value");
            box.value++;
            detector.recordFieldWrite(box, "value");
        });
        reader.start();
        reader.join();
        assertTrue(witness.get() == held, "a lost exchange returns the value it found");
        assertTrue(slot.get() == held, "and stores nothing");
        assertTrue(detector.analyzeRaceConditions().hasIssues(),
                "The exchange lost, so the box never reached the slot and the reader's get "
                        + "returned something else: nothing orders the writer before the reader.");
    }

    @Test
    @DisplayName("an update function sees the value its swap replaces, and is retried when it lost")
    void anUpdateIsAppliedToTheValueItReplaces() throws InterruptedException {
        AtomicReference<Object> slot = new AtomicReference<>(0);
        int threads = 4;
        int each = 500;
        Thread[] workers = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            workers[i] = new Thread(() -> {
                for (int n = 0; n < each; n++) {
                    TelemetryRegistry.updateAndGetAtomicReference(slot, old -> (Integer) old + 1);
                    TelemetryRegistry.getAndAccumulateAtomicReference(slot, 1,
                            (old, add) -> (Integer) old + (Integer) add);
                }
            });
            workers[i].start();
        }
        for (Thread worker : workers) {
            worker.join();
        }
        assertEquals(2 * threads * each, slot.get(), "no update may be lost or applied twice");
    }

    @Test
    @DisplayName("a swap that failed still publishes nothing to a get of the same object")
    void aFailedSwapStillPublishesNothing() throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        AtomicReference<Object> slot = new AtomicReference<>();
        TelemetryRegistry.setAtomicReference(slot, box); // this thread's store is the only one
        CountDownLatch refused = new CountDownLatch(1);
        AtomicReference<Boolean> swapped = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            box.value = 1;
            detector.recordFieldWrite(box, "value");
            swapped.set(TelemetryRegistry.compareAndSetAtomicReference(slot, new Object(), box));
            refused.countDown(); // unwoven, so it orders nothing as far as the model knows
        });
        Thread reader = new Thread(() -> {
            try {
                refused.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            Box got = (Box) TelemetryRegistry.getAtomicReference(slot);
            detector.recordFieldRead(got, "value");
            got.value++;
            detector.recordFieldWrite(got, "value");
        });
        writer.start();
        reader.start();
        writer.join();
        reader.join();
        assertEquals(Boolean.FALSE, swapped.get(), "the slot never held what the writer expected");
        assertTrue(detector.analyzeRaceConditions().hasIssues(),
                "The writer wrote the box and its swap failed, so the box the reader got is the "
                        + "one this thread stored before that write: nothing orders the write "
                        + "before the read. Announcing the swap must not have published it (#742).");
    }

    @Test
    @DisplayName("a get does not wait on a swap that stalls after its store, and is ordered after what the swapper did before it")
    void aSwapStalledAfterItsStoreIsWaitedForBrieflyAndStillOrdersItsReader() throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        AtomicReference<Object> slot = new AtomicReference<>();
        CountDownLatch stored = new CountDownLatch(1);
        CountDownLatch read = new CountDownLatch(1);
        Thread writer = new Thread(() -> {
            box.value = 1;
            detector.recordFieldWrite(box, "value");
            // A swap whose thread stalls between the store and the release: announced, stored
            // behind the hooks' back, and never released or ended while the reader looks.
            HappensBefore.swapping(slot, "value", box);
            slot.set(box);
            stored.countDown();
            try {
                read.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            HappensBefore.swapEnded();
        });
        long[] waitedNanos = new long[1];
        Thread reader = new Thread(() -> {
            try {
                stored.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            long before = System.nanoTime();
            Box got = (Box) TelemetryRegistry.getAtomicReference(slot);
            waitedNanos[0] = System.nanoTime() - before;
            detector.recordFieldRead(got, "value");
            got.value++;
            detector.recordFieldWrite(got, "value");
            read.countDown();
        });
        writer.start();
        reader.start();
        reader.join(TimeUnit.SECONDS.toMillis(30));
        boolean returned = !reader.isAlive();
        read.countDown();
        writer.join();
        reader.join();
        assertTrue(returned, "the get must return although the swap it waited for never ended");
        assertTrue(waitedNanos[0] < TimeUnit.SECONDS.toNanos(5),
                "the wait is bounded at a millisecond; this get took " + waitedNanos[0] + " ns");
        assertFalse(detector.analyzeRaceConditions().hasIssues(),
                "The reader's get returned the box while its swap was still announced and no "
                        + "release had stored it, so that swap put it there: what the swapper did "
                        + "before announcing is ordered before the read, however long the swapper "
                        + "then stays off its processor (a runner under load exceeds the "
                        + "millisecond the reader waits).");
    }

    /**
     * Runs a writer that sets {@code box.value}, announces a swap of {@code box} into
     * {@code slot} and stalls there without storing or releasing, and a reader that gets from
     * the slot while the writer is stalled and then uses {@code box}.
     *
     * @param meanwhile what this thread does between the announcement and the read
     * @return whether the detector reported the reader's use of the box
     */
    private static boolean reportedWithAStalledAnnouncement(AtomicReference<Object> slot, Box box,
                                                            RaceConditionDetector detector, Runnable meanwhile)
            throws InterruptedException {
        CountDownLatch announced = new CountDownLatch(1);
        CountDownLatch read = new CountDownLatch(1);
        Thread writer = new Thread(() -> {
            box.value = 1;
            detector.recordFieldWrite(box, "value");
            HappensBefore.swapping(slot, "value", box);
            announced.countDown();
            try {
                read.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            HappensBefore.swapEnded();
        });
        Thread reader = new Thread(() -> {
            TelemetryRegistry.getAtomicReference(slot);
            detector.recordFieldRead(box, "value");
            box.value++;
            detector.recordFieldWrite(box, "value");
            read.countDown();
        });
        writer.start();
        announced.await();
        meanwhile.run();
        reader.start();
        reader.join(TimeUnit.SECONDS.toMillis(30));
        read.countDown();
        writer.join();
        reader.join();
        return detector.analyzeRaceConditions().hasIssues();
    }

    @Test
    @DisplayName("a stalled swap of another object orders nothing for a get that returned something else")
    void aStalledSwapOfAnotherObjectPublishesNothing() throws InterruptedException {
        AtomicReference<Object> slot = new AtomicReference<>(new Box());
        assertTrue(reportedWithAStalledAnnouncement(slot, new Box(), new RaceConditionDetector(), () -> { }),
                "The get returned the object the slot already held, not the one being swapped "
                        + "in, so the announced swap never reached this reader.");
    }

    @Test
    @DisplayName("a get takes the release that stored its object, not a stalled announcement of the same object")
    void aReleaseThatStoredTheObjectWinsOverAStalledAnnouncementOfIt() throws InterruptedException {
        Box box = new Box();
        AtomicReference<Object> slot = new AtomicReference<>();
        assertTrue(reportedWithAStalledAnnouncement(slot, box, new RaceConditionDetector(),
                        () -> TelemetryRegistry.setAtomicReference(slot, box)), // this thread's store put the box there
                "The box was stored and released by this thread. The other thread's swap of the "
                        + "same box is only announced, so its write to the box is ordered before "
                        + "nothing the reader does.");
    }

    /**
     * A reader that reads the box, loses its processor while five other stores go through the
     * slot, and only then looks for the release of what it read. {@code before} says whether it
     * noted what the slot had released before its read. {@return whether its use was reported}
     */
    private static boolean lateLookupReported(boolean before) throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        AtomicReference<Object> slot = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            box.value = 1;
            detector.recordFieldWrite(box, "value");
            TelemetryRegistry.setAtomicReference(slot, box);
        });
        writer.start();
        writer.join();
        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch movedOn = new CountDownLatch(1);
        Thread reader = new Thread(() -> {
            // The halves of the get hook, with the reader's lost processor in between.
            Object released = before ? HappensBefore.releasedSoFar(slot, "value") : null;
            Box got = (Box) slot.get();
            read.countDown();
            try {
                movedOn.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            HappensBefore.acquireVolatileReference(slot, "value", got, released);
            detector.recordFieldRead(got, "value");
            got.value++;
            detector.recordFieldWrite(got, "value");
        });
        reader.start();
        read.await();
        for (int i = 0; i < 5; i++) {
            TelemetryRegistry.setAtomicReference(slot, new Object());
        }
        movedOn.countDown();
        reader.join();
        return detector.analyzeRaceConditions().hasIssues();
    }

    @Test
    @DisplayName("a reader that looks for its value's release five stores late still finds it")
    void aReleaseThatLandedBeforeTheReadIsNotLostToLaterStores() throws InterruptedException {
        assertTrue(lateLookupReported(false),
                "the case is only a test of the fix if a lookup after the read alone misses: the "
                        + "slot keeps its last four releases, and five followed the box's");
        assertFalse(lateLookupReported(true),
                "The writer wrote the box and set it, and the reader's read returned it: ordered. "
                        + "Five later stores pushed that release out of the slot's last four "
                        + "before the reader looked, but it had landed before the read, and what "
                        + "had landed then is what the hook hands over.");
    }

    /**
     * A box stored, ten other stores after it, and only then a lookup for the box's release, by a
     * reader that noted nothing before its read. {@code swapped} says whether the box went in by
     * a compare-and-set or a plain set. {@return whether the reader's use was reported}
     */
    private static boolean tenStoresLateReported(boolean swapped) throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        AtomicReference<Object> slot = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            box.value = 1;
            detector.recordFieldWrite(box, "value");
            if (swapped) {
                TelemetryRegistry.compareAndSetAtomicReference(slot, null, box);
            } else {
                TelemetryRegistry.setAtomicReference(slot, box);
            }
        });
        writer.start();
        writer.join();
        for (int i = 0; i < 10; i++) {
            TelemetryRegistry.setAtomicReference(slot, new Object());
        }
        Thread reader = new Thread(() -> {
            // What a get that returned the box before those stores does once it runs again.
            HappensBefore.acquireVolatileReference(slot, "value", box);
            detector.recordFieldRead(box, "value");
            box.value++;
            detector.recordFieldWrite(box, "value");
        });
        reader.start();
        reader.join();
        return detector.analyzeRaceConditions().hasIssues();
    }

    @Test
    @DisplayName("a slot that has been swapped keeps enough releases for a reader ten stores late")
    void aSwappedSlotKeepsMoreReleases() throws InterruptedException {
        assertTrue(tenStoresLateReported(false),
                "a slot nobody swaps keeps its last four releases, the limit #813 documents, so "
                        + "ten stores later the box's is gone and the read takes nothing");
        assertFalse(tenStoresLateReported(true),
                "A swap is released after its store, so on a busy slot completed swaps pile up "
                        + "between a read and its lookup; a slot that has been swapped keeps "
                        + "sixteen releases, and the box's is still among them ten stores later.");
    }

    /** How long a latch in these tests waits before the test fails instead of hanging. */
    private static final long LATCH_SECONDS = 30;

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(LATCH_SECONDS, TimeUnit.SECONDS), "a step of the test never happened");
    }

    /**
     * A reader that notes what the slot had released, reads the box a swap just stored, loses its
     * processor while {@code later} more swaps complete, and only then looks for the box's release
     * (#1331, #2127). {@code woven} says whether the box went in through the woven swap or behind
     * the hooks' back. {@return whether the reader's use was reported}
     */
    private static boolean swapsLateReported(boolean woven, int later) throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        AtomicReference<Object> slot = new AtomicReference<>();
        TelemetryRegistry.compareAndSetAtomicReference(slot, null, new Object()); // swapped before
        CountDownLatch noted = new CountDownLatch(1);
        CountDownLatch stored = new CountDownLatch(1);
        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch movedOn = new CountDownLatch(1);
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            try {
                // The halves of the get hook, with the reader's lost processor in between.
                Object released = HappensBefore.releasedSoFar(slot, "value");
                noted.countDown();
                await(stored);
                Box got = (Box) slot.get();
                read.countDown();
                await(movedOn);
                HappensBefore.acquireVolatileReference(slot, "value", got, released);
                detector.recordFieldRead(got, "value");
                got.value++;
                detector.recordFieldWrite(got, "value");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable e) {
                failed.set(e);
            }
        });
        Thread writer = new Thread(() -> {
            box.value = 1;
            detector.recordFieldWrite(box, "value");
            Object held = slot.get();
            if (woven) {
                TelemetryRegistry.compareAndSetAtomicReference(slot, held, box);
            } else {
                slot.compareAndSet(held, box); // unwoven: a store no release records
            }
        });
        reader.start();
        await(noted);
        writer.start();
        writer.join();
        stored.countDown();
        await(read);
        // Swaps of other objects, from a thread the reader never synchronises with.
        Thread swapper = new Thread(() -> {
            for (int i = 0; i < later; i++) {
                TelemetryRegistry.compareAndSetAtomicReference(slot, slot.get(), new Object());
            }
        });
        swapper.start();
        swapper.join();
        movedOn.countDown();
        reader.join(TimeUnit.SECONDS.toMillis(LATCH_SECONDS));
        assertFalse(reader.isAlive(), "the reader never finished");
        assertEquals(null, failed.get(), "the reader failed");
        return detector.analyzeRaceConditions().hasIssues();
    }

    @Test
    @DisplayName("a reader that looks for its value's release twenty swaps late still finds it (#1331)")
    void aReleaseTwentySwapsBehindTheLookupIsStillFound() throws InterruptedException {
        assertFalse(swapsLateReported(true, 20),
                "The writer wrote the box and swapped it in, and the reader's read returned it: "
                        + "ordered. The box's release landed after the reader noted what the slot "
                        + "had released, and twenty completed swaps pushed it out of the sixteen "
                        + "the slot keeps before the reader looked. The slot keeps the releases "
                        + "that last left its window, so the read still finds it. A six-thread "
                        + "Treiber stack on a four-core runner can reach this (#2127).");
    }

    @Test
    @DisplayName("a box no release stored is not found among the releases that left the window")
    void anObjectStoredBehindTheHooksTakesNoAgedRelease() throws InterruptedException {
        assertTrue(swapsLateReported(false, 20),
                "The box went in through an unwoven compareAndSet, so no release stored it: "
                        + "whatever left the slot's window was the release of another object, and "
                        + "the reader's use races the writer's write.");
    }

    @Test
    @DisplayName("a reader that comes so late that its value's release is gone takes the oldest that is kept")
    void aReaderIsOrderedHoweverLateItLooks() throws InterruptedException {
        for (int later : new int[] {47, 48, 49, 52, 300, 1_030}) {
            assertFalse(swapsLateReported(true, later),
                    later + " swaps late: a stack that eight threads push to and pop from as fast as they can gets "
                            + "that far while a reader has lost its processor.");
        }
    }

    @Test
    @DisplayName("a box no release stored is found neither in the window nor behind it, while anything the reader noted is kept")
    void anObjectStoredBehindTheHooksOrdersNobody() throws InterruptedException {
        for (int later : new int[] {0, 1, 14}) {
            assertTrue(swapsLateReported(false, later), later + " swaps late");
        }
    }

    @Test
    @DisplayName("a slot keeps no more than a few dozen of its releases, however often and by however many threads it is swapped")
    void aBusySlotKeepsLittle() throws InterruptedException {
        AllocationBudgets.assumeMeasurable(); // the heap is the JVM's: PIT's holds every other test class's threads too (#2311)
        int slots = 500;
        List<AtomicReference<Object>> busy = new ArrayList<>();
        for (int i = 0; i < slots; i++) {
            AtomicReference<Object> slot = new AtomicReference<>(-1L);
            TelemetryRegistry.compareAndSetAtomicReference(slot, -1L, 0L); // what is made once for all is made before we measure
            busy.add(slot);
        }
        long before = usedHeap();
        List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            Thread thread = new Thread(() -> {
                for (int round = 0; round < 150; round++) {
                    for (AtomicReference<Object> slot : busy) {
                        TelemetryRegistry.updateAndGetAtomicReference(slot, count -> (Long) count + 1);
                    }
                }
            });
            threads.add(thread);
            thread.start();
        }
        for (Thread thread : threads) {
            thread.join();
        }
        long perSlot = (usedHeap() - before) / slots;
        assertEquals(1_200L, busy.get(0).get());
        assertTrue(perSlot < 30_000, "each slot keeps " + perSlot + " bytes; with 1,024 releases kept it was 60,000 here, and 200,000 "
                + "in a run whose program swaps 2,000 slots and ran out of a heap of 512 MB");
    }

    private static long usedHeap() throws InterruptedException {
        Runtime runtime = Runtime.getRuntime();
        long used = Long.MAX_VALUE;
        Object ours = new Object();
        for (int i = 0; i < 5; i++) {
            System.gc();
            Thread.sleep(20);
            for (int call = 0; call < 5_000; call++) { // each drops the clocks of 256 of the objects that were collected (#2370)
                HappensBefore.release(ours);
            }
            used = Math.min(used, runtime.totalMemory() - runtime.freeMemory());
        }
        return used;
    }

    /**
     * {@code others} threads announce swaps of other objects into {@code slot} and stay announced;
     * one more sets {@code box.value}, announces a swap of the box, stores it and stalls before its
     * release; a reader gets the box and uses it. Every thread ends before this returns, so the
     * slot's tables are empty again. {@return whether the reader's use was reported}
     */
    private static boolean lastSwapperReported(AtomicReference<Object> slot, int others)
            throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        CountDownLatch announced = new CountDownLatch(others);
        CountDownLatch done = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < others; i++) {
            Thread other = new Thread(() -> {
                HappensBefore.swapping(slot, "value", new Object());
                announced.countDown();
                try {
                    done.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                HappensBefore.swapEnded();
            });
            other.start();
            threads.add(other);
        }
        await(announced);
        CountDownLatch stored = new CountDownLatch(1);
        Thread writer = new Thread(() -> {
            box.value = 1;
            detector.recordFieldWrite(box, "value");
            // The ninth swapper, stalled between its store and its release.
            HappensBefore.swapping(slot, "value", box);
            slot.set(box);
            stored.countDown();
            try {
                done.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            HappensBefore.swapEnded();
        });
        threads.add(writer);
        Thread reader = new Thread(() -> {
            try {
                stored.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            Box got = (Box) TelemetryRegistry.getAtomicReference(slot);
            detector.recordFieldRead(got, "value");
            got.value++;
            detector.recordFieldWrite(got, "value");
        });
        writer.start();
        reader.start();
        reader.join(TimeUnit.SECONDS.toMillis(LATCH_SECONDS));
        boolean returned = !reader.isAlive();
        done.countDown();
        for (Thread thread : threads) {
            thread.join(TimeUnit.SECONDS.toMillis(LATCH_SECONDS));
        }
        reader.join();
        assertTrue(returned, "the get must return although the swap it waited for never ended");
        return detector.analyzeRaceConditions().hasIssues();
    }

    @Test
    @DisplayName("a get waits for a ninth thread's stalled swap as for the first eight's, also once they have ended (#1330)")
    void aNinthConcurrentSwapperIsAnnouncedToo() throws InterruptedException {
        AtomicReference<Object> slot = new AtomicReference<>();
        String ordered = "Eight other threads were swapping the slot when the writer announced its swap "
                + "of the box, stored it, and stalled before its release. The reader's get returned "
                + "the box, so that swap put it there: the writer's write is ordered before the read, "
                + "whichever table of the swappers the writer found. With an eight-entry table the "
                + "ninth went unannounced and the read took nothing.";
        assertFalse(lastSwapperReported(slot, 8), ordered);
        assertFalse(lastSwapperReported(slot, 8), "The same again on the same slot, whose second table "
                + "now exists: each ended swap must have left the entry it took, not one in another "
                + "table, or a live swapper's entry is gone. " + ordered);
    }

    @Test
    @DisplayName("a ninth swap that ended leaves the first eight's announcements in place (#1330)")
    void anEndedOverflowSwapLeavesTheOthersAnnounced() throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        AtomicReference<Object> slot = new AtomicReference<>();
        List<Box> boxes = new ArrayList<>();
        CountDownLatch announced = new CountDownLatch(8);
        CountDownLatch done = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Box box = new Box();
            boxes.add(box);
            Thread swapper = new Thread(() -> {
                box.value = 1;
                detector.recordFieldWrite(box, "value");
                // Stalled between the store of its box and the release, as a slow swapper is.
                HappensBefore.swapping(slot, "value", box);
                announced.countDown();
                try {
                    done.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                HappensBefore.swapEnded();
            });
            swapper.start();
            threads.add(swapper);
        }
        try {
            await(announced);
            // A ninth swap that fails and ends while the eight are still announced.
            Thread ninth = new Thread(() -> {
                HappensBefore.swapping(slot, "value", new Object());
                HappensBefore.swapEnded();
            });
            ninth.start();
            ninth.join();
            for (Box box : boxes) {
                // What a get that returned this box does: no release stored it, so it waits for
                // the announced swap of it and takes that thread's clock.
                Thread reader = new Thread(() -> {
                    HappensBefore.acquireVolatileReference(slot, "value", box);
                    detector.recordFieldRead(box, "value");
                    box.value++;
                    detector.recordFieldWrite(box, "value");
                });
                reader.start();
                reader.join(TimeUnit.SECONDS.toMillis(LATCH_SECONDS));
            }
        } finally {
            done.countDown();
            for (Thread thread : threads) {
                thread.join(TimeUnit.SECONDS.toMillis(LATCH_SECONDS));
            }
        }
        assertFalse(detector.analyzeRaceConditions().hasIssues(),
                "Each of the eight boxes is being swapped in by the thread that wrote it, still "
                        + "announced. The ninth thread's swap went to the second table and ended "
                        + "there: had it cleared the entry of the same index in the first table, "
                        + "one box's reader would find no announcement and take nothing.");
    }

    @Test
    @DisplayName("up to 256 threads swapping one slot at once are announced, and the 257th is not")
    void announcementsStopAt256ConcurrentSwappers() throws InterruptedException {
        assertFalse(lastSwapperReported(new AtomicReference<>(), 255),
                "the 256th swapper is in the last of the 32 tables, so its reader waits for it");
        assertTrue(lastSwapperReported(new AtomicReference<>(), 256),
                "a 257th finds every table full and swaps unannounced, the limit the javadoc states; "
                        + "its reader takes nothing");
    }

    /** A field a {@link VarHandle} swaps; typed, so a swap expecting another type throws. */
    static final class Holder {
        volatile Box box;

        static final VarHandle BOX;

        static {
            try {
                BOX = MethodHandles.lookup().findVarHandle(Holder.class, "box", Box.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }

    @Test
    @DisplayName("a compareAndSet that throws ends its announcement, so a later get is not ordered after it (#1356)")
    void aSwapThatThrewLeavesNoAnnouncement() throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        Holder holder = new Holder();
        Holder.BOX.setVolatile(holder, box); // unwoven: a store no release records
        Thread writer = new Thread(() -> {
            box.value = 1;
            detector.recordFieldWrite(box, "value");
            // The field holds a Box, so expecting a String fails the handle's cast after the hook
            // has announced the swap of the box.
            assertThrows(ClassCastException.class, () ->
                    TelemetryRegistry.compareAndSetReferenceHandle(Holder.BOX, holder, "not a box", box));
        });
        writer.start();
        writer.join(); // unwoven, so it orders nothing as far as the model knows
        Thread reader = new Thread(() -> {
            Box got = (Box) TelemetryRegistry.getVolatileReferenceHandle(Holder.BOX, holder);
            detector.recordFieldRead(got, "value");
            got.value++;
            detector.recordFieldWrite(got, "value");
        });
        reader.start();
        reader.join();
        assertTrue(detector.analyzeRaceConditions().hasIssues(),
                "The writer's swap threw and stored nothing; the box the reader got was stored "
                        + "before the writer touched it, by a store no release records. A swap "
                        + "announcement the throw left behind would order the writer's write "
                        + "before the read, as if that swap had put the box there.");
    }
}
