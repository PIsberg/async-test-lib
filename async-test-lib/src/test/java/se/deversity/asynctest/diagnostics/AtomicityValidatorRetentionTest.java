package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.AllocationBudgets;
import se.deversity.asynctest.IsolatedJvm;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AtomicityValidator} lets go of the accesses of objects that died on one thread (#1595).
 *
 * <p>Every access to every owner was kept to the end of the run, so a body that makes objects and
 * drops them, a parser's nodes or a file system's buffers, ran the test JVM out of heap under the
 * agent: 19.9 million records in the issue's histogram. A collected owner that no round saw two
 * threads on cannot be part of a finding, so its records go at the next round's start; a raced one
 * keeps them, and its finding survives it.
 */
@IsolatedJvm("measures allocation or used heap, which the classes that ran before it change")
class AtomicityValidatorRetentionTest {

    private static final String FIELD = "com.example.Holder.value";

    /** A plain owner for the recorded accesses. */
    static final class Holder {
        int value;
    }

    @Test
    @DisplayName("owners one thread used and dropped are let go at the next round's start")
    void confinedOwnersAreLetGo() throws Exception {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        WeakReference<Holder> last = recordConfined(validator, 1000);
        for (int i = 0; i < 50 && (last.get() != null || validator.retainedAccessRecords() > 4); i++) {
            System.gc();
            Thread.sleep(20);
            validator.markInvocationStart();
        }
        assertNull(last.get(), "the owners were not collected");
        assertTrue(validator.retainedAccessRecords() <= 4,
                "records kept for owners no other thread touched: " + validator.retainedAccessRecords());
        assertFalse(validator.analyzeAtomicity().hasIssues());
    }

    @Test
    @DisplayName("an owner two threads raced in one round keeps its records, and its finding, after it dies")
    void aRacedOwnerKeepsItsFinding() throws Exception {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        WeakReference<Holder> raced = raceOnOneOwner(validator);
        for (int i = 0; i < 50 && raced.get() != null; i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertNull(raced.get(), "the owner was not collected");
        validator.markInvocationStart();
        assertTrue(validator.analyzeAtomicity().hasIssues(), "the evidence must outlive the owner");
    }

    @Test
    @DisplayName("a read that repeats the same thread's earlier read of a live owner is kept once (#1620)")
    void repeatedReadsOfALiveOwnerAreKeptOnce() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        Holder shared = new Holder();
        validator.recordFieldAccessOn(shared, FIELD, 1, true);
        for (int i = 0; i < 1000; i++) {
            validator.recordFieldAccessOn(shared, FIELD, shared.value, false);
        }
        assertEquals(2, validator.retainedAccessRecords(), "the write and one read");
        assertFalse(validator.analyzeAtomicity().hasIssues());
    }

    @Test
    @DisplayName("a write between two identical reads keeps the read after it (#1620)")
    void aWriteBetweenRepeatedReadsKeepsBoth() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        Holder shared = new Holder();
        validator.recordFieldAccessOn(shared, FIELD, 0, false);
        validator.recordFieldAccessOn(shared, FIELD, 0, false);
        validator.recordFieldAccessOn(shared, FIELD, 1, true);
        validator.recordFieldAccessOn(shared, FIELD, 1, false);
        validator.markInvocationStart();
        validator.recordFieldAccessOn(shared, FIELD, 1, false);
        assertEquals(4, validator.retainedAccessRecords(), "read, write, the read after it, and the next round's read");
    }

    @Test
    @DisplayName("an unguarded write still races a thread's many repeated reads of the owner (#1620)")
    void repeatedReadsStillRaceAWrite() throws Exception {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        Holder shared = new Holder();
        CyclicBarrier both = new CyclicBarrier(2);
        Thread reader = new Thread(() -> {
            try {
                both.await();
                for (int i = 0; i < 500; i++) {
                    validator.recordFieldAccessOn(shared, FIELD, shared.value, false);
                }
                both.await();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        Thread writer = new Thread(() -> {
            try {
                both.await();
                validator.recordFieldAccessOn(shared, FIELD, 7, true);
                both.await();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        reader.start();
        writer.start();
        reader.join();
        writer.join();
        assertTrue(validator.retainedAccessRecords() < 500, "repeats kept: " + validator.retainedAccessRecords());
        assertTrue(validator.analyzeAtomicity().hasIssues(), "the race must survive the repeats being dropped");
    }

    @Test
    @DisplayName("reads that differ only in their clock keep the first and the latest of each run (#1629)")
    void aRunOfReadsKeepsItsFirstAndLatest() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        Holder shared = new Holder();
        Object elsewhere = new Object();
        validator.recordFieldAccessOn(shared, FIELD, 1, true);
        for (int i = 0; i < 1000; i++) {
            validator.recordFieldAccessOn(shared, FIELD, shared.value, false);
            HappensBefore.release(elsewhere); // the next read carries a newer clock
        }
        assertEquals(3, validator.retainedAccessRecords(), "the write, the run's first read and its latest");
        assertFalse(validator.analyzeAtomicity().hasIssues());
    }

    @Test
    @DisplayName("an unguarded write still races a thread's run of reads whose clock keeps moving (#1629)")
    void aRunOfReadsStillRacesAWrite() throws Exception {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        Holder shared = new Holder();
        CyclicBarrier both = new CyclicBarrier(2);
        Thread reader = new Thread(() -> {
            Object elsewhere = new Object();
            try {
                both.await();
                for (int i = 0; i < 500; i++) {
                    validator.recordFieldAccessOn(shared, FIELD, shared.value, false);
                    HappensBefore.release(elsewhere);
                }
                both.await();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        Thread writer = new Thread(() -> {
            try {
                both.await();
                validator.recordFieldAccessOn(shared, FIELD, 7, true);
                both.await();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        reader.start();
        writer.start();
        reader.join();
        writer.join();
        assertTrue(validator.retainedAccessRecords() < 50, "a run kept whole: " + validator.retainedAccessRecords());
        assertTrue(validator.analyzeAtomicity().hasIssues(), "the race must survive the run being shortened");
    }

    @Test
    @DisplayName("looking for owners to let go costs a few reads of each record, however long the run (#1768)")
    void theCostOfLettingGoGrowsWithTheRunNotWithItsSquare() throws Exception {
        AtomicityValidator validator = new AtomicityValidator();
        java.util.List<Holder> kept = new java.util.ArrayList<>();
        int rounds = 100;
        int recorded = 0;
        for (int round = 0; round < rounds; round++) {
            validator.markInvocationStart();
            for (int i = 0; i < 200; i++) {
                Holder h = new Holder();
                kept.add(h);
                validator.recordFieldAccessOn(h, FIELD, i, true);
                validator.recordFieldAccessOn(h, FIELD, i, false);
            }
            WeakReference<Holder> dropped = recordConfined(validator, 20);
            recorded += 2 * 220;
            for (int i = 0; i < 20 && dropped.get() != null; i++) {
                System.gc();
                Thread.sleep(2);
            }
            assertNull(dropped.get(), "the owners were not collected");
        }
        validator.markInvocationStart();
        long read = validator.recordsReadToRelease();
        assertTrue(read > 0, "nothing was ever looked at");
        assertTrue(read <= 20L * recorded, "read " + read + " records to let some go, of " + recorded + " recorded");
        assertEquals(rounds * 200, kept.size()); // the kept owners are alive to here
        int letGo = recorded - validator.retainedAccessRecords();
        assertTrue(letGo >= 2000, "let go of " + letGo + " records of the 4000 on dropped owners");
    }

    @Test
    @DisplayName("owners dropped late, after a long history, are let go once there are enough of them (#1768)")
    void ownersDroppedAfterALongHistoryAreLetGo() throws Exception {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        java.util.List<Holder> kept = new java.util.ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            Holder h = new Holder();
            kept.add(h);
            validator.recordFieldAccessOn(h, FIELD, i, true);
            validator.recordFieldAccessOn(h, FIELD, i, false);
        }
        WeakReference<Holder> first = recordConfined(validator, 10);
        for (int i = 0; i < 50 && (first.get() != null || validator.recordsReadToRelease() == 0); i++) {
            System.gc();
            Thread.sleep(20);
            validator.markInvocationStart();
        }
        assertTrue(validator.recordsReadToRelease() > 0, "the first clean-up set the size to compare with");
        // Fewer new records than half the history, but enough dead owners to be worth a look.
        WeakReference<Holder> last = recordConfined(validator, 600);
        for (int i = 0; i < 50 && (last.get() != null || validator.retainedAccessRecords() > 4100); i++) {
            System.gc();
            Thread.sleep(20);
            validator.markInvocationStart();
        }
        assertTrue(validator.retainedAccessRecords() <= 4100,
                "kept " + validator.retainedAccessRecords() + " records, 4000 of them on live owners");
        assertEquals(2000, kept.size()); // the kept owners are alive to here
    }

    /** Records a write then a read on each of {@code n} fresh owners from one fresh thread. */
    private static WeakReference<Holder> recordConfined(AtomicityValidator validator, int n) throws InterruptedException {
        AtomicReference<WeakReference<Holder>> last = new AtomicReference<>();
        Thread t = new Thread(() -> {
            for (int i = 0; i < n; i++) {
                Holder h = new Holder();
                validator.recordFieldAccessOn(h, FIELD, i, true);
                h.value = i;
                validator.recordFieldAccessOn(h, FIELD, h.value, false);
                last.set(new WeakReference<>(h));
            }
        });
        t.start();
        t.join();
        return last.get();
    }

    /** Two threads read then write one owner with no lock, in one round; {@return a weak reference to it} */
    private static WeakReference<Holder> raceOnOneOwner(AtomicityValidator validator) throws Exception {
        AtomicReference<Holder> shared = new AtomicReference<>(new Holder());
        WeakReference<Holder> ref = new WeakReference<>(shared.get());
        CyclicBarrier both = new CyclicBarrier(2);
        Thread[] workers = new Thread[2];
        for (int i = 0; i < 2; i++) {
            workers[i] = new Thread(() -> {
                try {
                    both.await();
                    Holder h = shared.get();
                    validator.recordFieldAccessOn(h, FIELD, h.value, false);
                    both.await();
                    validator.recordFieldAccessOn(h, FIELD, h.value + 1, true);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            workers[i].start();
        }
        for (Thread w : workers) {
            w.join();
        }
        shared.set(null);
        return ref;
    }

    @Test
    @DisplayName("enough collected owners are let go within the round, from the record path")
    void manyCollectedOwnersAreLetGoWithinTheRound() throws Exception {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        int owners = AtomicityValidator.RELEASE_BATCH + 808;
        WeakReference<Holder> last = recordConfined(validator, owners);
        // Within the round, owners are let go a batch at a time, so the collected owners the
        // reference queue hands over after a batch wait for the next batch or the next round.
        // At least one batch must have gone: two records an owner, two more per extra call.
        int bound = 2 * (owners - AtomicityValidator.RELEASE_BATCH) + 2 * 50;
        for (int i = 0; i < 50 && (last.get() != null || validator.retainedAccessRecords() > bound); i++) {
            System.gc();
            Thread.sleep(20);
            recordConfined(validator, 1); // an access, not a round start, polls the collected owners
        }
        assertNull(last.get(), "the owners were not collected");
        assertTrue(validator.retainedAccessRecords() <= bound,
                "records kept within the round: " + validator.retainedAccessRecords() + " of "
                        + 2 * owners + ", more than one batch of " + AtomicityValidator.RELEASE_BATCH
                        + " owners released allows (" + bound + ")");
    }

    @Test
    @DisplayName("a let-go owner's takes are still counted")
    void takesOfLetGoOwnersAreStillCounted() throws Exception {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        AtomicReference<WeakReference<Holder>> ref = new AtomicReference<>();
        Thread t = new Thread(() -> {
            Holder h = new Holder();
            validator.recordFieldAccessOn(h, FIELD, 1, true);
            validator.recordOwnershipTaken(System.identityHashCode(h), Thread.currentThread().threadId());
            validator.recordFieldAccessOn(h, FIELD, 1, false);
            ref.set(new WeakReference<>(h));
        });
        t.start();
        t.join();
        int before = validator.ownershipTakes();
        for (int i = 0; i < 50 && (ref.get().get() != null || validator.retainedAccessRecords() > 0); i++) {
            System.gc();
            Thread.sleep(20);
            validator.markInvocationStart();
        }
        assertTrue(validator.retainedAccessRecords() == 0, "the owner's records were not let go");
        assertTrue(before >= 1 && validator.ownershipTakes() == before,
                "takes counted before " + before + ", after " + validator.ownershipTakes());
    }

    @Test
    @DisplayName("an access repeated on a known object costs less than the names it used to join (#2068)")
    void aRepeatedAccessStaysCheap() {
        AllocationBudgets.assumeMeasurable();
        AtomicityValidator validator = new AtomicityValidator();
        Holder owner = new Holder();
        readTimes(validator, owner, 1000); // the entries it makes once
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long before = threads.getCurrentThreadAllocatedBytes();
        readTimes(validator, owner, 10_000);
        long perAccess = (threads.getCurrentThreadAllocatedBytes() - before) / 10_000;
        // 200 interpreted and 64 compiled; 264 with the joined key alone, 392 before all of #2068.
        assertTrue(perAccess < 240, "bytes per access: " + perAccess);
    }

    private static void readTimes(AtomicityValidator validator, Holder owner, int times) {
        for (int i = 0; i < times; i++) {
            validator.recordFieldAccessUnderLocks(FIELD, null, false, 7L, 0L, 0, 0, false,
                    Integer.MIN_VALUE, System.identityHashCode(owner), 0, owner, null, 0L);
        }
    }
}
