package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

public class AtomicNonAtomicUpdateDetectorTest {

    /** Runs a woven get then set of {@code atomic} on its own thread and waits for it (#1157). */
    private static void readThenStoreOnANewThread(AtomicNonAtomicUpdateDetector d, Object atomic)
            throws InterruptedException {
        Thread thread = new Thread(() -> {
            d.agentRead(atomic);
            d.agentStore(atomic);
        });
        thread.start();
        thread.join();
    }

    @Test
    void wovenGetThenSetFromTwoThreadsOfARoundIsReported() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        readThenStoreOnANewThread(d, counter);
        readThenStoreOnANewThread(d, counter);
        assertTrue(d.analyze().hasIssues(),
                "two threads read then stored with nothing in common held, so an update can be lost");
    }

    @Test
    void aWovenPairIsAPromptAndARecordedPairStaysAVerdict() throws InterruptedException {
        var woven = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        readThenStoreOnANewThread(woven, counter);
        readThenStoreOnANewThread(woven, counter);
        assertEquals(List.of(TrustTier.PROMPT),
                woven.analyze().grades().stream().map(GradedFindings.Grade::tier).toList(),
                "the agent sees calls and not values, so a woven pair cannot claim a verdict");

        var recorded = new AtomicNonAtomicUpdateDetector();
        recorded.recordGet(counter, "counter", Thread.currentThread());
        recorded.recordSet(counter, "counter", Thread.currentThread());
        assertEquals(List.of(TrustTier.VERDICT),
                recorded.analyze().grades().stream().map(GradedFindings.Grade::tier).toList(),
                "the test's own record call is what says the update was compound");
    }

    /** A woven get then store of {@code stored} on a reference, on its own thread (#1174). */
    private static void readThenStoreReference(AtomicNonAtomicUpdateDetector d, Object reference,
                                               Object stored) throws InterruptedException {
        Thread thread = new Thread(() -> {
            d.agentRead(reference);
            d.agentReferenceStore(reference, stored);
        });
        thread.start();
        thread.join();
    }

    @Test
    void aReferenceStoredFromItsOwnReadByTwoThreadsIsReported() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        Object reference = new java.util.concurrent.atomic.AtomicReference<>();
        readThenStoreReference(d, reference, List.of("first"));
        readThenStoreReference(d, reference, List.of("second"));
        assertTrue(d.analyze().hasIssues(), "each store can overwrite the update the other built");
    }

    @Test
    void aStatusFlagSetAfterAReadIsCorrect() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        Object reference = new java.util.concurrent.atomic.AtomicReference<>();
        readThenStoreReference(d, reference, Thread.State.RUNNABLE);
        readThenStoreReference(d, reference, Thread.State.RUNNABLE);
        assertFalse(d.analyze().hasIssues(),
                "an enum is a status, which is how Jackson's drainStatus is kept: nothing built from "
                        + "the read is lost");
    }

    @Test
    void aReferenceClearedAfterAReadIsCorrect() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        Object reference = new java.util.concurrent.atomic.AtomicReference<>();
        readThenStoreReference(d, reference, null);
        readThenStoreReference(d, reference, null);
        assertFalse(d.analyze().hasIssues(), "null builds on nothing the read returned");
    }

    // #2300: two updates of which one is over before the other reads lose nothing.

    /** A woven get then set as the agent feeds it, the atomic's own release and acquire included. */
    private static void update(AtomicNonAtomicUpdateDetector d, AtomicInteger atomic) {
        read(d, atomic);
        store(d, atomic);
    }

    private static int read(AtomicNonAtomicUpdateDetector d, AtomicInteger atomic) {
        d.agentRead(atomic);
        int value = atomic.get();
        HappensBefore.acquireVolatile(atomic, "value", value);
        return value;
    }

    private static void store(AtomicNonAtomicUpdateDetector d, AtomicInteger atomic) {
        d.agentStore(atomic);
        int next = atomic.get() + 1;
        HappensBefore.releaseVolatile(atomic, "value", next);
        atomic.set(next);
    }

    /** Runs {@code task} on {@code pool} as a woven submit does, and waits for it as a woven get does. */
    private static void runAndWait(java.util.concurrent.ExecutorService pool, Runnable task) throws Exception {
        HappensBefore.Stamp submitted = HappensBefore.handOff();
        HappensBefore.receive(pool.submit(() -> {
            HappensBefore.receive(submitted);
            task.run();
            return HappensBefore.handOff();
        }).get());
    }

    /** Hands {@code body} two pools of one thread each. */
    private static void withTwoThreads(OnTwoThreads body) throws Exception {
        var first = java.util.concurrent.Executors.newSingleThreadExecutor();
        var second = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            body.run(first, second);
        } finally {
            first.shutdownNow();
            second.shutdownNow();
        }
    }

    private interface OnTwoThreads {
        void run(java.util.concurrent.ExecutorService first, java.util.concurrent.ExecutorService second)
                throws Exception;
    }

    @Test
    void updatesInTasksThatWaitForEachOtherAreCorrect() throws Exception {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        withTwoThreads((first, second) -> {
            for (int i = 0; i < 3; i++) { // so that each thread has touched the atomic before
                runAndWait(first, () -> update(d, counter));
                runAndWait(second, () -> update(d, counter));
            }
        });
        assertEquals(6, counter.get());
        assertEquals(List.of(), d.analyze().violations, "each task began after the one before it had ended");
    }

    @Test
    void aCheckInFrontOfAnOrderedUpdateIsCorrectToo() throws Exception {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        Runnable bounded = () -> {
            if (read(d, counter) < 10) {
                update(d, counter);
            }
        };
        withTwoThreads((first, second) -> {
            runAndWait(first, bounded);
            runAndWait(second, bounded);
            assertEquals(2, read(d, counter), "what the submitter may ask between them");
            runAndWait(first, bounded);
        });
        assertEquals(List.of(), d.analyze().violations, "the order was there before the check read anything");
    }

    @Test
    void anOrderThatOnlyTheAtomicGivesIsNoExcuse() throws Exception {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        withTwoThreads((first, second) -> {
            first.submit(() -> update(d, counter)).get();
            second.submit(() -> {
                if (read(d, counter) < 10) { // from here on the first update is ordered before this thread
                    update(d, counter);
                }
            }).get();
        });
        assertTrue(d.analyze().hasIssues(), "they race whenever they overlap; this time they happened not to");
    }

    @Test
    void anOrderTheAtomicGaveEarlierIsNoExcuseAfterItWasWrittenAgain() throws Exception {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        withTwoThreads((first, second) -> {
            first.submit(() -> update(d, counter)).get();
            second.submit(() -> {
                read(d, counter); // learns of the first update, from the atomic
                d.agentIncrement(counter);
                counter.incrementAndGet();
                update(d, counter);
            }).get();
        });
        assertTrue(d.analyze().hasIssues(), "a pair is asked about once, when the thread may first have learned of it");
    }

    @Test
    void aSwapOrAnIncrementLearnsFromTheAtomicAsAReadDoes() throws Exception {
        for (boolean swap : new boolean[] {true, false}) {
            var d = new AtomicNonAtomicUpdateDetector();
            AtomicInteger counter = new AtomicInteger();
            withTwoThreads((first, second) -> {
                first.submit(() -> update(d, counter)).get();
                second.submit(() -> {
                    if (swap) {
                        d.agentSwap(counter);
                    } else {
                        d.agentIncrement(counter);
                    }
                    HappensBefore.acquireVolatile(counter, "value", counter.getAndIncrement());
                    update(d, counter);
                }).get();
            });
            assertTrue(d.analyze().hasIssues(), swap ? "through a swap" : "through an increment");
        }
    }

    @Test
    void aValueReadBeforeTheOtherUpdateIsLostHoweverLongItsStoreWaits() throws Exception {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        withTwoThreads((first, second) -> {
            read(d, counter);
            runAndWait(first, () -> update(d, counter));
            store(d, counter);
        });
        assertTrue(d.analyze().hasIssues(), "the store overwrites an update made since its read");
    }

    @Test
    void anUpdateOrderedAfterOneOfTwoRacesWithTheOther() throws Exception {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        withTwoThreads((first, second) -> {
            runAndWait(first, () -> update(d, counter));
            update(d, counter);
            assertEquals(List.of(), d.analyze().violations, "after the first, which it waited for");
            second.submit(() -> update(d, counter)).get();
        });
        assertTrue(d.analyze().hasIssues(), "nobody told the second thread of either");
    }

    @Test
    void aLaterUpdateOfTheThreadThatWasWaitedForIsNotExcused() throws Exception {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        withTwoThreads((first, second) -> {
            runAndWait(first, () -> update(d, counter));
            read(d, counter);
            first.submit(() -> update(d, counter)).get(); // not waited for, as far as the clocks know
            update(d, counter);
        });
        assertTrue(d.analyze().hasIssues(), "only the first of its updates came before");
    }

    @Test
    void wovenGetThenSetFromOneWriterIsCorrect() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        readThenStoreOnANewThread(d, counter);
        Thread reader = new Thread(() -> d.agentRead(counter));
        reader.start();
        reader.join();
        assertFalse(d.analyze().hasIssues(), "one writer among readers loses nothing");
    }

    @Test
    void wovenGetThenSetByTwoThreadsInDifferentRoundsIsCorrect() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        readThenStoreOnANewThread(d, counter);
        d.markInvocationStart();
        readThenStoreOnANewThread(d, counter);
        assertFalse(d.analyze().hasIssues(), "the harness orders rounds, so neither can lose the other's");
    }

    /** Runs a woven get then set of {@code atomic} under {@code lock} on its own thread. */
    private static void readThenStoreUnderALock(AtomicNonAtomicUpdateDetector d, Object atomic,
                                                Object lock) throws InterruptedException {
        Thread thread = new Thread(() -> {
            HeldLocks.acquired(lock);
            try {
                d.agentRead(atomic);
                d.agentStore(atomic);
            } finally {
                HeldLocks.released(lock);
            }
        });
        thread.start();
        thread.join();
    }

    @Test
    void wovenGetThenSetUnderOneLockIsCorrect() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        Object lock = new Object();
        readThenStoreUnderALock(d, counter, lock);
        readThenStoreUnderALock(d, counter, lock);
        assertFalse(d.analyze().hasIssues(), "one lock held across both pairs excludes them");
    }

    @Test
    void aLockFreeReadBesideALockedUpdateIsCorrect() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        Object lock = new Object();
        for (int i = 0; i < 2; i++) {
            Thread thread = new Thread(() -> {
                d.agentRead(counter);
                HeldLocks.acquired(lock);
                try {
                    d.agentRead(counter);
                    d.agentStore(counter);
                } finally {
                    HeldLocks.released(lock);
                }
            });
            thread.start();
            thread.join();
        }
        assertFalse(d.analyze().hasIssues(),
                "the shape of a segment count: a lock-free read decides nothing, and the update "
                        + "reads and stores under the lock");
    }

    @Test
    void wovenGetThenSetUnderTwoLocksIsReported() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        readThenStoreUnderALock(d, counter, new Object());
        readThenStoreUnderALock(d, counter, new Object());
        assertTrue(d.analyze().hasIssues(), "two different locks exclude nothing");
    }

    @Test
    void aReadOutsideTheLockThenAStoreInsideItIsReported() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        Object lock = new Object();
        for (int i = 0; i < 2; i++) {
            Thread thread = new Thread(() -> {
                d.agentRead(counter);
                HeldLocks.acquired(lock);
                try {
                    d.agentStore(counter);
                } finally {
                    HeldLocks.released(lock);
                }
            });
            thread.start();
            thread.join();
        }
        assertTrue(d.analyze().hasIssues(), "the value stored was read before the lock was taken");
    }

    @Test
    void wovenCompareAndSetEndsThePendingRead() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        for (int i = 0; i < 2; i++) {
            Thread thread = new Thread(() -> {
                d.agentRead(counter);
                d.agentSwap(counter);
                d.agentStore(counter);
            });
            thread.start();
            thread.join();
        }
        assertFalse(d.analyze().hasIssues(), "a CAS loop's read is spent by the CAS, not by a later reset");
    }

    @Test
    void testNoIssuesWhenEmpty() {
        var d = new AtomicNonAtomicUpdateDetector();
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void testNoIssuesWhenCasUsed() {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger(0);
        Thread t = Thread.currentThread();
        d.recordGet(counter, "counter", t);
        d.recordCas(counter, "counter", t); // CAS clears the pending get
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void testNoIssuesWhenSetWithoutPriorGet() {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger(0);
        d.recordSet(counter, "counter", Thread.currentThread()); // set without prior get — not a violation
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void testDetectsGetThenSet() {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger(0);
        Thread t = Thread.currentThread();
        d.recordGet(counter, "counter", t);
        d.recordSet(counter, "counter", t); // non-atomic update
        assertTrue(d.analyze().hasIssues());
        assertTrue(d.analyze().violations.get(0).contains("counter"));
    }

    @Test
    void testDetectsMultipleAtomics() {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger ai = new AtomicInteger();
        AtomicLong    al = new AtomicLong();
        Thread t = Thread.currentThread();
        d.recordGet(ai, "ai", t);
        d.recordSet(ai, "ai", t);
        d.recordGet(al, "al", t);
        d.recordSet(al, "al", t);
        assertTrue(d.analyze().hasIssues());
        assertEquals(2, d.analyze().violations.size());
    }

    @Test
    void testCasAfterGetPreventsViolation() {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger(0);
        Thread t = Thread.currentThread();
        d.recordGet(counter, "counter", t);
        d.recordCas(counter, "counter", t); // successful CAS — clears pending get
        d.recordSet(counter, "counter", t); // subsequent set has no pending get to flag
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void testNullSafety() {
        var d = new AtomicNonAtomicUpdateDetector();
        assertDoesNotThrow(() -> {
            d.recordGet(null, "x", Thread.currentThread());
            d.recordSet(null, "x", Thread.currentThread());
            d.recordCas(null, "x", Thread.currentThread());
            AtomicInteger ai = new AtomicInteger();
            d.recordGet(ai, "x", null);
            d.recordSet(ai, "x", null);
        });
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void testReportToStringContainsFixHint() {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        Thread t = Thread.currentThread();
        d.recordGet(counter, "counter", t);
        d.recordSet(counter, "counter", t);
        String s = d.analyze().toString();
        assertTrue(s.contains("ATOMIC NON-ATOMIC UPDATE"));
        assertTrue(s.contains("Fix"));
        assertTrue(s.contains("compareAndSet"));
    }

    // #1727: without a location nobody can tell which AtomicInteger a finding is about.
    @Test
    void aWovenFindingSaysWhereTheAtomicWasUpdated() throws InterruptedException {
        var pair = new AtomicNonAtomicUpdateDetector();
        AtomicInteger stored = new AtomicInteger();
        for (int i = 0; i < 3; i++) {
            onAnotherThread(() -> storeFromOnePlace(pair, stored));
        }
        assertNames(pair.analyze(), "accessed at: set AtomicNonAtomicUpdateDetectorTest.storeFromOnePlace("
                + "AtomicNonAtomicUpdateDetectorTest.java:", "storeFromOnePlace");

        var check = new AtomicNonAtomicUpdateDetector();
        AtomicInteger admitted = new AtomicInteger();
        check.agentRead(admitted);
        onAnotherThread(() -> check.agentIncrement(admitted));
        admitFromAnotherPlace(check, admitted);
        assertNames(check.analyze(), "accessed at: update AtomicNonAtomicUpdateDetectorTest.admitFromAnotherPlace("
                + "AtomicNonAtomicUpdateDetectorTest.java:", "admitFromAnotherPlace");
    }

    @Test
    void anUpdateUnderALockCapturesNoLocation() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        for (int i = 0; i < 3; i++) {
            onAnotherThread(() -> {
                synchronized (counter) {
                    storeFromOnePlace(d, counter);
                }
            });
        }
        assertFalse(d.analyze().toString().contains("accessed at"), "nothing to locate: " + d.analyze());
    }

    private static void assertNames(AtomicNonAtomicUpdateDetector.AtomicNonAtomicUpdateReport report,
                                    String place, String method) {
        assertTrue(report.toString().contains(place), "was:\n" + report);
        assertEquals(method, report.structuredViolations.get(0).sites().get(0).methodName());
        assertFalse(report.violations.get(0).contains("accessed at"),
                "the finding's own line must not change, or recorded baselines stop matching");
    }

    private static void storeFromOnePlace(AtomicNonAtomicUpdateDetector d, AtomicInteger atomic) {
        d.agentRead(atomic);
        d.agentStore(atomic);
    }

    private static void admitFromAnotherPlace(AtomicNonAtomicUpdateDetector d, AtomicInteger atomic) {
        d.agentIncrement(atomic);
    }

    /** Runs {@code step} on its own thread and waits for it. */
    private static void onAnotherThread(Runnable step) throws InterruptedException {
        Thread thread = new Thread(step);
        thread.start();
        thread.join();
    }

    @Test
    void aGetThenAnIncrementWithAnotherThreadsWriteBetweenIsReported() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger admitted = new AtomicInteger();
        d.agentRead(admitted);
        onAnotherThread(() -> d.agentIncrement(admitted));
        d.agentIncrement(admitted);

        var report = d.analyze();
        assertTrue(report.hasIssues(),
                "this thread checked the atomic, another thread wrote it, and this thread then "
                        + "incremented it on the strength of a stale check (#1249)");
        assertEquals(List.of(TrustTier.PROMPT),
                report.grades().stream().map(GradedFindings.Grade::tier).toList(),
                "the agent cannot see that the increment depended on the check, so it is a prompt");
    }

    @Test
    void aCheckThenIncrementOfAFieldThroughAnUpdaterIsReportedUnderTheFieldsName() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        Object receiver = new Object();
        Object key = new Object(); // what HappensBefore.fieldKey hands the hooks for receiver's field
        d.agentRead(key, "Admissions.admitted", receiver);
        onAnotherThread(() -> d.agentIncrement(key, "Admissions.admitted", receiver));
        d.agentIncrement(key, "Admissions.admitted", receiver);

        var report = d.analyze();
        assertTrue(report.hasIssues(), "the same check-then-act as on an atomic, through a field (#1275)");
        assertTrue(report.toString().contains("Admissions.admitted"),
                "the finding names the field, not the key object: " + report);
    }

    @Test
    void anIncrementOfAnotherFieldDoesNotPairWithTheCheck() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        Object receiver = new Object();
        Object checked = new Object();
        Object incremented = new Object();
        d.agentRead(checked, "Admissions.admitted", receiver);
        onAnotherThread(() -> d.agentIncrement(incremented, "Admissions.rejected", receiver));
        d.agentIncrement(incremented, "Admissions.rejected", receiver);
        assertFalse(d.analyze().hasIssues(),
                "two fields of one object are two slots: a check of one is not the check of the other");
    }

    @Test
    void aGetThenAnIncrementWithNoWriteBetweenIsCorrect() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger admitted = new AtomicInteger();
        d.agentRead(admitted);
        d.agentIncrement(admitted);
        onAnotherThread(() -> {
            d.agentRead(admitted);
            d.agentIncrement(admitted);
        });
        assertFalse(d.analyze().hasIssues(),
                "no write landed between either thread's check and its increment");
    }

    @Test
    void aStandaloneIncrementIsCorrect() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicLong hits = new AtomicLong();
        d.agentIncrement(hits);
        onAnotherThread(() -> d.agentIncrement(hits));
        d.agentIncrement(hits);
        assertFalse(d.analyze().hasIssues(), "an increment no check preceded is one atomic update");
    }

    @Test
    void aGetThenCompareAndSetLoopIsCorrect() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger admitted = new AtomicInteger();
        d.agentRead(admitted);
        onAnotherThread(() -> d.agentIncrement(admitted));
        d.agentSwap(admitted); // the compareAndSet that failed
        d.agentRead(admitted);
        d.agentSwap(admitted); // the retry that won
        assertFalse(d.analyze().hasIssues(), "a CAS loop re-checks after every lost race");
    }

    @Test
    void aWriteBetweenTheCheckAndTheIncrementInAnotherRoundIsNotCounted() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger admitted = new AtomicInteger();
        d.agentRead(admitted);
        d.markInvocationStart();
        onAnotherThread(() -> d.agentIncrement(admitted));
        d.agentIncrement(admitted);
        assertFalse(d.analyze().hasIssues(),
                "a check left pending when a round ended must not pair with the next round's "
                        + "increment, which the runner orders after it");
    }

    @Test
    void aCheckAndIncrementUnderALockHeldAcrossBothIsNotReported() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger admitted = new AtomicInteger();
        Object lock = new Object();
        HeldLocks.acquired(lock); // what the agent records for a woven monitor enter
        try {
            d.agentRead(admitted);
            onAnotherThread(() -> d.agentIncrement(admitted));
            d.agentIncrement(admitted);
        } finally {
            HeldLocks.released(lock);
        }
        assertFalse(d.analyze().hasIssues(),
                "a lock held across the check and the increment is how bounded admission is "
                        + "usually guarded; the writer that skipped it is a different finding");
    }

    @Test
    void getThenSetUnderTheAtomicsOwnMonitorIsNotALostUpdate() throws Exception {
        AtomicNonAtomicUpdateDetector d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        Runnable body = () -> {
            for (int i = 0; i < 100; i++) {
                synchronized (counter) {
                    d.recordGet(counter, "counter", Thread.currentThread());
                    counter.set(counter.get() + 1);
                    d.recordSet(counter, "counter", Thread.currentThread());
                }
            }
        };
        Thread a = new Thread(body, "guarded-a");
        Thread b = new Thread(body, "guarded-b");
        a.start(); b.start(); a.join(); b.join();
        assertFalse(d.analyze().hasIssues(),
            "get+set inside synchronized(counter) is mutually excluded and cannot lose an update; "
                + "a VERDICT-tier detector must consult the lockset like its siblings: " + d.analyze());
    }

    @Test
    void aGetInOneRoundAndASetInTheNextAreNotPaired() {
        AtomicNonAtomicUpdateDetector d = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        Thread t = Thread.currentThread();
        d.recordGet(counter, "counter", t);
        d.markInvocationStart();          // the runner orders rounds; a pool thread is reused across them
        d.recordSet(counter, "counter", t);
        assertFalse(d.analyze().hasIssues(),
            "a pending get must not survive the round boundary on a reused pool thread");
    }

    // ---- The lock is judged within one round ---------------------------------------------------
    //
    // The runner finishes one round before it starts the next, so a lock that guarded every
    // get+set of one round says nothing about the next round's. These drive the detector through
    // an installed context, the way a run does, so the rounds are the runner's.

    private static se.deversity.asynctest.AsyncTestContext updateContext() {
        return new se.deversity.asynctest.AsyncTestContext(
            se.deversity.asynctest.AsyncTestConfig.builder().detectAtomicNonAtomicUpdates(true).build());
    }

    /** Starts one worker per body, each with {@code ctx} installed, and waits for all of them. */
    private static void runWorkers(se.deversity.asynctest.AsyncTestContext ctx, Runnable... bodies)
            throws InterruptedException {
        Thread[] workers = new Thread[bodies.length];
        for (int i = 0; i < bodies.length; i++) {
            Runnable body = bodies[i];
            workers[i] = new Thread(() -> {
                se.deversity.asynctest.AsyncTestContext.install(ctx);
                try {
                    body.run();
                } finally {
                    se.deversity.asynctest.AsyncTestContext.uninstall();
                }
            }, "worker-" + i);
        }
        for (Thread worker : workers) worker.start();
        for (Thread worker : workers) worker.join();
    }

    /** A get+set on {@code counter} inside {@code synchronized (lock)}, with the lock declared. */
    private static Runnable getThenSetUnder(Object lock, AtomicInteger counter) {
        return () -> {
            synchronized (lock) {
                try (var held = se.deversity.asynctest.AsyncTestContext.holdingLock(lock)) {
                    var d = se.deversity.asynctest.AsyncTestContext.atomicNonAtomicUpdateDetector();
                    int v = counter.get();
                    d.recordGet(counter, "counter", Thread.currentThread());
                    counter.set(v + 1);
                    d.recordSet(counter, "counter", Thread.currentThread());
                }
            }
        };
    }

    private static AtomicNonAtomicUpdateDetector detectorOf(se.deversity.asynctest.AsyncTestContext ctx) {
        se.deversity.asynctest.AsyncTestContext.install(ctx);
        try {
            return se.deversity.asynctest.AsyncTestContext.atomicNonAtomicUpdateDetector();
        } finally {
            se.deversity.asynctest.AsyncTestContext.uninstall();
        }
    }

    @Test
    void aDifferentLockInEachRoundIsNotInconsistentLocking() throws Exception {
        var ctx = updateContext();
        AtomicInteger counter = new AtomicInteger();
        for (Object lock : new Object[] {new Object(), new Object()}) {
            ctx.markInvocationStart();
            runWorkers(ctx, getThenSetUnder(lock, counter), getThenSetUnder(lock, counter));
        }
        var report = detectorOf(ctx).analyze();
        assertFalse(report.hasIssues(),
            "each round guarded every get+set with one lock; nothing crosses the round boundary: "
                + report);
    }

    @Test
    void twoThreadsInOneRoundUnderDifferentLocksStillFire() throws Exception {
        var ctx = updateContext();
        AtomicInteger counter = new AtomicInteger();
        ctx.markInvocationStart();
        runWorkers(ctx, getThenSetUnder(new Object(), counter), getThenSetUnder(new Object(), counter));
        assertTrue(detectorOf(ctx).analyze().hasIssues(),
            "two locks in one round exclude nothing from each other");
    }

    // ---- An ordered hand-off inside one round (#792) -------------------------------------------
    //
    // SelfGuard starts its lockset again where the happens-before model orders a thread's access
    // after the previous owner's (#746), and sawUnguardedRound() reads that lockset. The edge
    // orders every get and set before it ahead of every one after it, so no set can land between
    // a get and its set on the other side: one lock before the hand-off and another after it lose
    // no update. With no edge the model sees, the same two locks are two locks in one round.

    /**
     * {@return whether a get+set under one lock, then a get+set under another after a latch,
     * reports}
     *
     * @param ordered whether the latch goes through the woven hooks, the edge the model sees
     */
    private static boolean handOffBetweenTwoLocksReported(boolean ordered) throws Exception {
        var ctx = updateContext();
        AtomicInteger counter = new AtomicInteger();
        var handedOver = new java.util.concurrent.CountDownLatch(1);
        Runnable first = getThenSetUnder(new Object(), counter);
        Runnable second = getThenSetUnder(new Object(), counter);
        ctx.markInvocationStart();
        runWorkers(ctx, () -> {
            first.run();
            if (ordered) {
                se.deversity.asynctest.AgentConcurrencyUtilHooks.countDown(handedOver);
            } else {
                handedOver.countDown();
            }
        }, () -> {
            try {
                if (ordered) {
                    se.deversity.asynctest.AgentConcurrencyUtilHooks.await(handedOver);
                } else {
                    handedOver.await();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            second.run();
        });
        return detectorOf(ctx).analyze().hasIssues();
    }

    @Test
    void aDifferentLockOnEachSideOfAnOrderedHandOffIsNotALostUpdate() throws Exception {
        assertFalse(handOffBetweenTwoLocksReported(true),
            "every get+set before the hand-off happens before every one after it");
    }

    @Test
    void aDifferentLockOnEachSideOfAHandOffTheModelNeverSawStillFires() throws Exception {
        assertTrue(handOffBetweenTwoLocksReported(false),
            "nothing orders the second get+set after the first, and their locks differ");
    }

    // ---- An owner whose clock dropped the hand-off (#821, #830) --------------------------------
    //
    // A clock keeps at most HappensBefore.MAX_ENTRIES threads. B takes the counter over from A,
    // then learns of more threads than that, so its clock no longer knows A. B's next get+set
    // still follows the hand-off in program order, after the one that took the counter over, so
    // its lockset is judged from the hand-off, as SharedMessageDigestDetectorTest pins for the
    // digest. Checked against B's clock instead, it fell back to the whole round and read A's
    // lock and B's as two locks in one round.

    /**
     * {@return whether A's get+set under one lock, then B's under another after an ordered
     * hand-off, then B's again once B's clock dropped A, reports}
     *
     * @param guardedLater whether B's later get+set holds the lock B took the counter over under,
     *                     rather than none
     */
    private static boolean droppedClockReported(boolean guardedLater) throws Exception {
        var ctx = updateContext();
        AtomicInteger counter = new AtomicInteger();
        var handedOver = new java.util.concurrent.CountDownLatch(1);
        var aThread = new AtomicLong();
        var forgotA = new java.util.concurrent.atomic.AtomicBoolean();
        Object bLock = new Object();
        Runnable first = getThenSetUnder(new Object(), counter);
        Runnable bTakes = getThenSetUnder(bLock, counter);
        Runnable bLater = guardedLater ? getThenSetUnder(bLock, counter) : () -> {
            var d = se.deversity.asynctest.AsyncTestContext.atomicNonAtomicUpdateDetector();
            int v = counter.get();
            d.recordGet(counter, "counter", Thread.currentThread());
            counter.set(v + 1);
            d.recordSet(counter, "counter", Thread.currentThread());
        };
        ctx.markInvocationStart();
        runWorkers(ctx, () -> {
            aThread.set(Thread.currentThread().threadId());
            first.run();
            se.deversity.asynctest.AgentConcurrencyUtilHooks.countDown(handedOver);
        }, () -> {
            try {
                se.deversity.asynctest.AgentConcurrencyUtilHooks.await(handedOver);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            bTakes.run();
            SharedMessageDigestDetectorTest.learnOfMoreThreadsThanAClockKeeps();
            forgotA.set(HappensBefore.current().countOf(aThread.get()) == 0);
            bLater.run();
        });
        assertTrue(forgotA.get(), "precondition: B's clock dropped A");
        return detectorOf(ctx).analyze().hasIssues();
    }

    @Test
    void anOwnerWhoseClockDroppedTheHandOffStillJudgesFromIt() throws Exception {
        assertFalse(droppedClockReported(true),
            "every get+set of B's holds B's lock and follows A's in program order after the hand-off");
    }

    @Test
    void anUnguardedGetThenSetByAnOwnerWhoseClockDroppedTheHandOffStillFires() throws Exception {
        assertTrue(droppedClockReported(false),
            "B's later get+set holds no lock; the hand-off excuses A's lock, not a missing one");
    }

    /** The detector releases a subject the code under test dropped (#918). */
    @Test
    void doesNotKeepARecordedSubjectAlive() throws InterruptedException {
        AtomicNonAtomicUpdateDetector d = new AtomicNonAtomicUpdateDetector();
        AbstractInstanceDetectorTest.assertNotRetained(Object::new, a -> d.recordGet(a, null, Thread.currentThread()));
    }

    // ---- #1961: a compareAndSet that publishes a state before the field its readers need ----

    /** A circuit breaker's shape: the state slot and a volatile field read alongside it. */
    static final class Breaker {
        final java.util.concurrent.atomic.AtomicReference<String> state =
                new java.util.concurrent.atomic.AtomicReference<>("CLOSED");
        volatile long nextRetry;
    }

    /** An object that has the same field and no part in the state. */
    static final class Bystander {
        volatile long nextRetry;
    }

    private static final String NEXT_RETRY = "com.example.Breaker.nextRetry";

    /** What a woven field instruction does first in a JVM with field weaving. */
    @org.junit.jupiter.api.BeforeAll
    static void fieldWeavingIsOn() {
        AtomicNonAtomicUpdateDetector.fieldsWoven();
    }

    /** A breaker whose state slot is declared by its superclass. */
    static final class SubBreaker extends BreakerBase {
        volatile long nextRetry;
    }

    static class BreakerBase {
        final java.util.concurrent.atomic.AtomicReference<String> state =
                new java.util.concurrent.atomic.AtomicReference<>("CLOSED");
    }

    /** Runs {@code body} on a thread named {@code name} and waits for it, failures propagated. */
    private static void on(String name, Runnable body) throws InterruptedException {
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread t = new Thread(() -> {
            try {
                body.run();
            } catch (Throwable e) {
                failure.set(e);
            }
        }, name);
        t.start();
        t.join();
        assertNull(failure.get(), () -> name + " failed: " + failure.get());
    }

    /** The publisher's swap, as the woven compareAndSet reports it. */
    private static void swap(AtomicNonAtomicUpdateDetector d, java.util.concurrent.atomic.AtomicReference<String> slot,
                             String from, String to) {
        d.agentSwap(slot);
        if (slot.compareAndSet(from, to)) {
            d.agentPublished(slot, to);
        }
    }

    /** A reader's get of the slot, then its read of {@code owner}'s field. */
    private static void readStateThenField(AtomicNonAtomicUpdateDetector d,
                                           java.util.concurrent.atomic.AtomicReference<String> slot, Object owner) {
        d.agentRead(slot);
        d.agentObserved(slot, slot.get());
        AtomicNonAtomicUpdateDetector.volatileRead(owner, NEXT_RETRY);
    }

    /** Ordering between the two sides. */
    enum Order { CAS_READ_WRITE, WRITE_CAS_READ, CAS_WRITE_READ }

    /**
     * The publisher swaps the state to OPEN and writes {@code fieldOwner}'s nextRetry; the reader,
     * once the swap is visible, reads the state and then nextRetry. {@code order} places the
     * write before the swap, between the swap and the read, or after the read.
     */
    private static AtomicNonAtomicUpdateDetector.AtomicNonAtomicUpdateReport publication(
            Breaker breaker, Object fieldOwner, Order order) throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        var swapped = new java.util.concurrent.CountDownLatch(1);
        var written = new java.util.concurrent.CountDownLatch(1);
        var readDone = new java.util.concurrent.CountDownLatch(1);
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread publisher = new Thread(() -> {
            try {
                if (order == Order.WRITE_CAS_READ) {
                    AtomicNonAtomicUpdateDetector.volatileWritten(fieldOwner, NEXT_RETRY);
                }
                d.agentSwap(breaker.state);
                assertTrue(breaker.state.compareAndSet("CLOSED", "OPEN"));
                d.agentPublished(breaker.state, "OPEN");
                if (order == Order.CAS_WRITE_READ) {
                    AtomicNonAtomicUpdateDetector.volatileWritten(fieldOwner, NEXT_RETRY);
                    written.countDown();
                }
                swapped.countDown();
                if (order == Order.CAS_READ_WRITE) {
                    assertTrue(readDone.await(10, java.util.concurrent.TimeUnit.SECONDS));
                    AtomicNonAtomicUpdateDetector.volatileWritten(fieldOwner, NEXT_RETRY);
                }
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "publisher");
        Thread reader = new Thread(() -> {
            try {
                assertTrue(swapped.await(10, java.util.concurrent.TimeUnit.SECONDS));
                d.agentRead(breaker.state);
                d.agentObserved(breaker.state, breaker.state.get());
                AtomicNonAtomicUpdateDetector.volatileRead(fieldOwner, NEXT_RETRY);
                readDone.countDown();
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "reader");
        publisher.start();
        reader.start();
        publisher.join();
        reader.join();
        assertNull(failure.get(), () -> "a side failed: " + failure.get());
        return d.analyze();
    }

    @Test
    void aFieldReadAfterTheStateWasPublishedAndBeforeThePublisherWroteItIsReported()
            throws InterruptedException {
        Breaker breaker = new Breaker();
        var report = publication(breaker, breaker, Order.CAS_READ_WRITE);
        assertTrue(report.hasIssues(), "the reader saw OPEN and then the old nextRetry");
        String text = report.toString();
        assertTrue(text.contains("Breaker.state") && text.contains("Breaker.nextRetry")
                && text.contains("'reader'") && text.contains("'publisher'"), text);
        assertEquals(List.of(TrustTier.PROMPT),
                report.grades().stream().map(GradedFindings.Grade::tier).toList(),
                "whether the reader acts on the field is not observed");
    }

    @Test
    void aFieldWrittenBeforeTheCompareAndSetIsSilent() throws InterruptedException {
        Breaker breaker = new Breaker();
        assertFalse(publication(breaker, breaker, Order.WRITE_CAS_READ).hasIssues(),
                "the patched order: the field is written before the state that publishes it");
    }

    @Test
    void aFieldReadAfterThePublisherWroteItIsSilent() throws InterruptedException {
        Breaker breaker = new Breaker();
        assertFalse(publication(breaker, breaker, Order.CAS_WRITE_READ).hasIssues(),
                "the reader read the field after it was written");
    }

    @Test
    void aFieldOfAnObjectThatDoesNotHoldTheStateIsSilent() throws InterruptedException {
        assertFalse(publication(new Breaker(), new Bystander(), Order.CAS_READ_WRITE).hasIssues(),
                "the field belongs to an object the state slot is no part of");
    }

    @Test
    void thePublishersOwnReadIsSilent() {
        var d = new AtomicNonAtomicUpdateDetector();
        Breaker breaker = new Breaker();
        d.agentSwap(breaker.state);
        breaker.state.compareAndSet("CLOSED", "OPEN");
        d.agentPublished(breaker.state, "OPEN");
        d.agentRead(breaker.state);
        d.agentObserved(breaker.state, "OPEN");
        AtomicNonAtomicUpdateDetector.volatileRead(breaker, NEXT_RETRY);
        AtomicNonAtomicUpdateDetector.volatileWritten(breaker, NEXT_RETRY);
        assertFalse(d.analyze().hasIssues(), "one thread reads its own writes in order");
    }

    /**
     * The publisher is one long-lived thread, so steps on it are handed to it in turn and the
     * reader's steps run on threads of their own in between.
     */
    private static final class Publisher implements AutoCloseable {
        private final java.util.concurrent.BlockingQueue<Runnable> steps = new java.util.concurrent.LinkedBlockingQueue<>();
        private final java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
        private final Thread thread;

        private void loop() {
            try {
                while (true) {
                    Runnable step = steps.take();
                    if (step == STOP) return;
                    step.run();
                    done.countDown();
                }
            } catch (Throwable t) {
                failure.set(t);
            }
        }

        private static final Runnable STOP = () -> { };
        private volatile java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(0);

        Publisher() {
            this("publisher");
        }

        Publisher(String name) {
            thread = new Thread(this::loop, name);
            thread.start();
        }

        void run(Runnable step) throws InterruptedException {
            done = new java.util.concurrent.CountDownLatch(1);
            steps.add(step);
            assertTrue(done.await(10, java.util.concurrent.TimeUnit.SECONDS), "the publisher step never ran");
            assertNull(failure.get());
        }

        @Override
        public void close() throws InterruptedException {
            steps.add(STOP);
            thread.join();
            assertNull(failure.get(), () -> "the publisher failed: " + failure.get());
        }
    }

    @Test
    void aFixedOrderRunTwiceIsSilent() throws InterruptedException {
        // Review of #1961: next = t; cas(..) twice. The second stamp follows the first swap and
        // prepares the second, so it is withdrawn when the publisher swaps again.
        var d = new AtomicNonAtomicUpdateDetector();
        Breaker b = new Breaker();
        try (Publisher p = new Publisher()) {
            p.run(() -> {
                AtomicNonAtomicUpdateDetector.volatileWritten(b, NEXT_RETRY);
                swap(d, b.state, "CLOSED", "OPEN");
            });
            on("reader", () -> readStateThenField(d, b.state, b));
            p.run(() -> {
                AtomicNonAtomicUpdateDetector.volatileWritten(b, NEXT_RETRY);
                swap(d, b.state, "CLOSED", "OPEN"); // fails: already open, and ends the window
            });
        }
        assertFalse(d.analyze().hasIssues(), "every stamp came before the swap it went with");
    }

    @Test
    void thePublishersOwnReadOfTheStateEndsItsWindow() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        Breaker b = new Breaker();
        try (Publisher p = new Publisher()) {
            p.run(() -> {
                swap(d, b.state, "CLOSED", "OPEN");
                d.agentRead(b.state);
                d.agentObserved(b.state, b.state.get());
            });
            on("reader", () -> readStateThenField(d, b.state, b));
            p.run(() -> AtomicNonAtomicUpdateDetector.volatileWritten(b, NEXT_RETRY));
        }
        assertFalse(d.analyze().hasIssues(), "the write came after the publisher moved on");
    }

    @Test
    void aWindowDoesNotOutliveItsRound() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        Breaker b = new Breaker();
        try (Publisher p = new Publisher(); Publisher r = new Publisher("reader")) {
            p.run(() -> swap(d, b.state, "CLOSED", "OPEN"));
            r.run(() -> {
                d.agentRead(b.state);
                d.agentObserved(b.state, b.state.get());
            });
            d.markInvocationStart(); // both windows belong to the round that just ended
            r.run(() -> AtomicNonAtomicUpdateDetector.volatileRead(b, NEXT_RETRY));
            p.run(() -> AtomicNonAtomicUpdateDetector.volatileWritten(b, NEXT_RETRY));
        }
        assertFalse(d.analyze().hasIssues(), "the runner orders rounds, so the swap and the write are of another round");
    }

    @Test
    void aReaderOfAValueAPlainSetStoredSawNoPublication() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        Breaker b = new Breaker();
        try (Publisher p = new Publisher()) {
            p.run(() -> swap(d, b.state, "CLOSED", "OPEN"));
            on("setter", () -> {
                d.agentReferenceStore(b.state, "OPEN");
                b.state.set("OPEN");
            });
            on("reader", () -> readStateThenField(d, b.state, b));
            p.run(() -> AtomicNonAtomicUpdateDetector.volatileWritten(b, NEXT_RETRY));
        }
        assertFalse(d.analyze().hasIssues(), "the OPEN the reader saw was the set's, not the swap's");
    }

    @Test
    void aStateFieldDeclaredByASuperclassCounts() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        SubBreaker b = new SubBreaker();
        try (Publisher p = new Publisher()) {
            p.run(() -> swap(d, b.state, "CLOSED", "OPEN"));
            on("reader", () -> readStateThenField(d, b.state, b));
            p.run(() -> AtomicNonAtomicUpdateDetector.volatileWritten(b, NEXT_RETRY));
        }
        var report = d.analyze();
        assertTrue(report.hasIssues() && report.toString().contains("BreakerBase.state"), report.toString());
    }

    @Test
    void aHolderWhoseModuleIsClosedToTheLibraryIsNamed() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        Breaker b = new Breaker();
        java.util.concurrent.Phaser closed = new java.util.concurrent.Phaser(); // AtomicReference fields java.base does not open
        on("publisher", () -> {
            swap(d, b.state, "CLOSED", "OPEN");
            AtomicNonAtomicUpdateDetector.volatileWritten(closed, "java.util.concurrent.Phaser.state");
        });
        assertEquals("java.util.concurrent.Phaser", d.unreadableHolder(),
                "its AtomicReference fields could not be read, so it may hold the slot unseen (#2100)");
    }

    @Test
    void aHolderIsJudgedByItsReadableFieldBeforeItsClosedOnesCount() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        PhaserBreaker b = new PhaserBreaker();
        on("publisher", () -> {
            swap(d, b.state, "CLOSED", "OPEN");
            AtomicNonAtomicUpdateDetector.volatileWritten(b, NEXT_RETRY);
        });
        on("reader", () -> readStateThenField(d, b.state, b));
        assertNull(d.unreadableHolder(), "its own readable field holds the slot, so its closed ones do not matter");
    }

    @Test
    void aClosedFieldIsNamedByTheClassThatDeclaresIt() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        Breaker b = new Breaker();
        on("publisher", () -> {
            swap(d, b.state, "CLOSED", "OPEN");
            AtomicNonAtomicUpdateDetector.volatileWritten(new PhaserBreaker(), NEXT_RETRY);
        });
        assertEquals("java.util.concurrent.Phaser", d.unreadableHolder(),
                "the package to open is Phaser's, not the subclass's");
    }

    /** Readable state of its own, over the {@code AtomicReference} fields java.base keeps closed. */
    static final class PhaserBreaker extends java.util.concurrent.Phaser {
        final java.util.concurrent.atomic.AtomicReference<String> state =
                new java.util.concurrent.atomic.AtomicReference<>("CLOSED");
        volatile long nextRetry;
    }

    @Test
    void aHolderTheLibraryCanReadIsNotNamed() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        Breaker b = new Breaker();
        on("publisher", () -> {
            swap(d, b.state, "CLOSED", "OPEN");
            AtomicNonAtomicUpdateDetector.volatileWritten(new Breaker(), NEXT_RETRY); // read: it holds another slot
        });
        on("bystander", () -> AtomicNonAtomicUpdateDetector.volatileWritten(
                new java.util.concurrent.Phaser(), "java.util.concurrent.Phaser.state")); // in no window
        assertNull(d.unreadableHolder(), "a readable holder is ruled out, and one written in no window is never asked");
    }

    @Test
    void findingsOfEveryRoundAreKept() throws InterruptedException {
        var d = new AtomicNonAtomicUpdateDetector();
        for (int round = 0; round < 2; round++) {
            d.markInvocationStart();
            Breaker b = new Breaker();
            try (Publisher p = new Publisher()) {
                p.run(() -> swap(d, b.state, "CLOSED", "OPEN"));
                on("reader", () -> readStateThenField(d, b.state, b));
                p.run(() -> AtomicNonAtomicUpdateDetector.volatileWritten(b, NEXT_RETRY));
            }
        }
        String text = d.analyze().toString();
        assertTrue(text.contains(": 2 read(s) of Breaker.nextRetry"), text);
    }
}
