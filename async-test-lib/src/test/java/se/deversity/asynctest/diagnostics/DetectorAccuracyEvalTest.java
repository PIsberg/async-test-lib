package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import javax.crypto.Mac;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.StampedLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The detector-accuracy eval: buggy code versus its correctly synchronized twin, with the
 * outcome of every pair pinned so the published numbers cannot drift from the code.
 *
 * <p><strong>Why this exists.</strong> The per-detector unit tests prove each analyzer's
 * arithmetic, and {@link se.deversity.asynctest.DetectionCoverageTest} proves which detectors
 * are reachable from a bare {@code @AsyncTest}. Neither answers the question an adopter
 * actually has: when a detector fires, was the code wrong? These pairs answer it in both
 * directions, and {@code docs/analysis/detector-accuracy-eval.md} publishes the table this
 * class enforces.
 *
 * <p><strong>The false-positive assertions are deliberate</strong>, in the
 * {@code DetectionCoverageTest} tradition of writing a limitation down and checking it
 * instead of assuming it away. Most shared-instance detectors reduce their input to "how
 * many threads touched this object" and carry no representation of locks, so a correctly
 * synchronized twin records the identical event stream and fires the identical finding.
 * If one of those assertions fails because a detector went <em>silent</em> on its safe
 * twin, that is good news: the detector gained synchronization awareness. Flip the
 * assertion and update the eval doc in the same change.
 */
@DisplayName("Detector accuracy eval: buggy code vs synchronized twin")
class DetectorAccuracyEvalTest {

    /** Runs the two actions on two freshly started threads that collide on a barrier,
     * then joins both, so every recording genuinely happens from distinct live threads.
     * A worker that fails fails the calling test: a swallowed failure removes that worker's
     * recordings, and what is left is a detector asserted against half its input (#413).
     * Captured inside the runnable, not via setUncaughtExceptionHandler, because the
     * uncaught-handler pair below asserts on exactly which handler a worker carries. */
    private static void onTwoThreads(Runnable first, Runnable second) throws InterruptedException {
        CyclicBarrier barrier = new CyclicBarrier(2);
        java.util.concurrent.atomic.AtomicReference<Throwable> died =
                new java.util.concurrent.atomic.AtomicReference<>();
        Runnable sync1 = () -> { await(barrier); first.run(); };
        Runnable sync2 = () -> { await(barrier); second.run(); };
        Thread t1 = new Thread(capturing(sync1, died));
        Thread t2 = new Thread(capturing(sync2, died));
        t1.start();
        t2.start();
        t1.join();
        t2.join();
        if (died.get() != null) {
            throw new AssertionError(
                    "a worker thread failed instead of completing its recordings, so the "
                            + "detector under test saw only part of its input", died.get());
        }
    }

    /** {@return {@code work}, with any failure parked in {@code died} for the join to rethrow} */
    private static Runnable capturing(Runnable work,
            java.util.concurrent.atomic.AtomicReference<Throwable> died) {
        return () -> {
            try {
                work.run();
            } catch (Throwable failure) {
                died.compareAndSet(null, failure);
            }
        };
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The harness's own contract, pinned because #413 was this harness and not a detector.
     *
     * <p>Before the fix, a worker's uncaught exception vanished: {@code join} returned, the
     * test asserted against a detector that had seen half its input, and the only symptom was
     * an assertion message with the evidence already gone.
     */
    @Test
    @DisplayName("harness: a worker that dies fails the test instead of vanishing (#413)")
    void onTwoThreadsPropagatesAWorkerDeath() {
        AssertionError propagated = org.junit.jupiter.api.Assertions.assertThrows(
                AssertionError.class,
                () -> onTwoThreads(
                        () -> { throw new IllegalStateException("worker died"); },
                        () -> { }));
        assertTrue(propagated.getCause() instanceof IllegalStateException,
                "the worker's own failure must ride along as the cause, or the next "
                        + "occurrence is again diagnosed from nothing");
    }

    // ---- LazyCollectionMisuseDetector (#852) ----

    /**
     * Two threads each compute one element of one lazy collection, and each mapping function
     * computes the other element inside its own: element 0's reads 1 and 1's reads 0. The JDK breaks
     * that cycle only when one thread holds both; spread across two it is a deadlock. Recorded
     * through the overloads that take the collection itself (#776), which the eval did not cover.
     */
    @Test
    @DisplayName("lazy collection: a dependency cycle across two threads fires (true positive)")
    void lazyCollectionFiresOnACrossThreadCycle() throws InterruptedException {
        LazyCollectionMisuseDetector detector = new LazyCollectionMisuseDetector();
        Object grid = new Object();
        onTwoThreads(
                () -> computeWithin(detector, grid, 0, 1),
                () -> computeWithin(detector, grid, 1, 0));

        LazyCollectionMisuseDetector.Report report = detector.analyze();
        assertTrue(report.structuredViolations.stream()
                        .anyMatch(v -> "circularElementDependency".equals(v.attributes().get("issue"))),
                "element 0's mapping function computes 1 and 1's computes 0; a lazy-collection "
                        + "detector that misses a cycle misses the deadlock it exists for. Each element "
                        + "is also computed twice, so the cycle finding itself is asserted: " + report);
    }

    @Test
    @DisplayName("lazy collection: the same reads made after each computation ends stay silent")
    void lazyCollectionStaysSilentWhenReadsFollowTheComputations() throws InterruptedException {
        LazyCollectionMisuseDetector detector = new LazyCollectionMisuseDetector();
        Object grid = new Object();
        onTwoThreads(
                () -> computeThenRead(detector, grid, 0, 1),
                () -> computeThenRead(detector, grid, 1, 0));

        assertFalse(detector.analyze().hasIssues(),
                "each element is computed once, by one thread, and read by the other only after its "
                        + "computation returned; nothing waits on anything: " + detector.analyze());
    }

    /** Computes element {@code outer} of {@code grid}, whose mapping function computes {@code inner}. */
    private static void computeWithin(LazyCollectionMisuseDetector d, Object grid, int outer, int inner) {
        Thread me = Thread.currentThread();
        d.recordGet(grid, "grid", outer, me);
        d.recordComputeStart(grid, "grid", outer, me);
        d.recordGet(grid, "grid", inner, me);
        d.recordComputeStart(grid, "grid", inner, me);
        d.recordComputeEnd(grid, "grid", inner, me, "cell" + inner);
        d.recordComputeEnd(grid, "grid", outer, me, "cell" + outer);
    }

    /** Computes element {@code own} of {@code grid}, then reads {@code other} once that has returned. */
    private static void computeThenRead(LazyCollectionMisuseDetector d, Object grid, int own, int other) {
        Thread me = Thread.currentThread();
        d.recordGet(grid, "grid", own, me);
        d.recordComputeStart(grid, "grid", own, me);
        d.recordComputeEnd(grid, "grid", own, me, "cell" + own);
        d.recordGet(grid, "grid", other, me);
    }

    // ---- RaceConditionDetector ----

    @Test
    @DisplayName("race: unsynchronized concurrent writes fire (true positive)")
    void raceDetectorFiresOnUnsynchronizedWrites() throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        Counter shared = new Counter();
        Runnable increment = () -> {
            detector.recordFieldRead(shared, "value");
            shared.value++;
            detector.recordFieldWrite(shared, "value");
        };
        onTwoThreads(increment, increment);

        assertTrue(detector.analyze().hasIssues(),
                "Two threads incrementing an unsynchronized int is the canonical lost "
                        + "update; a race detector that misses it detects nothing");
    }

    @Test
    @DisplayName("race: the synchronized twin fires identically (pinned false positive)")
    void raceDetectorFiresOnTheSynchronizedTwinToo() throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        Counter shared = new Counter();
        Object lock = new Object();
        Runnable increment = () -> {
            synchronized (lock) {
                detector.recordFieldRead(shared, "value");
                shared.value++;
                detector.recordFieldWrite(shared, "value");
            }
        };
        onTwoThreads(increment, increment);

        assertTrue(detector.analyze().hasIssues(),
                "PINNED FALSE POSITIVE: the increments are fully lock-protected and the code is "
                        + "correct, but nothing told the library about this lock. It is neither "
                        + "the shared instance's own monitor, which holdsLock can answer for, nor "
                        + "a lock declared through AsyncTestContext.holdingLock, and a plain "
                        + "synchronized block on a third object emits no callback anyone can "
                        + "observe. The next test is the same lock, declared, and it is silent. "
                        + "If this one goes silent too, the library found a way to see undeclared "
                        + "monitors - flip the assertion and update detector-accuracy-eval.md");
    }

    @Test
    @DisplayName("race: the same external lock, declared, is recognised and stays silent")
    void raceDetectorIsSilentWhenTheExternalLockIsDeclared() throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        Counter shared = new Counter();
        ReentrantLock lock = new ReentrantLock();
        Runnable increment = () -> {
            try (var held = AsyncTestContext.holdingLock(lock)) {
                lock.lock();
                try {
                    detector.recordFieldRead(shared, "value");
                    shared.value++;
                    detector.recordFieldWrite(shared, "value");
                } finally {
                    lock.unlock();
                }
            }
        };
        onTwoThreads(increment, increment);

        assertFalse(detector.analyze().hasIssues(),
                "The increments are lock-protected exactly as in the test above; the only "
                        + "difference is that this lock was declared, so the detector can see "
                        + "that one lock covered every access. Reporting here would be reporting "
                        + "the fix. If this fires, the fingerprint is not reaching the record "
                        + "path - check that recordFieldRead/Write still call "
                        + "HeldLocks.lockFingerprint(object) at record time rather than later");
    }

    @Test
    @DisplayName("race: two threads on different declared locks is still a race")
    void raceDetectorFiresWhenThreadsDeclareDifferentLocks() throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        Counter shared = new Counter();
        ReentrantLock first = new ReentrantLock();
        ReentrantLock second = new ReentrantLock();
        AtomicBoolean useFirst = new AtomicBoolean(true);
        Runnable increment = () -> {
            ReentrantLock mine = useFirst.getAndSet(false) ? first : second;
            try (var held = AsyncTestContext.holdingLock(mine)) {
                mine.lock();
                try {
                    detector.recordFieldRead(shared, "value");
                    shared.value++;
                    detector.recordFieldWrite(shared, "value");
                } finally {
                    mine.unlock();
                }
            }
        };
        onTwoThreads(increment, increment);

        assertTrue(detector.analyze().hasIssues(),
                "Each thread held a lock and they were different locks, so neither excluded the "
                        + "other and the lost update is exactly as available as with no locks. A "
                        + "model that only asked 'was something held' would call this guarded, "
                        + "which is why the comparison is between the sets and not their emptiness");
    }

    @Test
    @DisplayName("race: the synchronized(shared) twin stays silent (true negative since guard-on-self)")
    void raceDetectorStaysSilentWhenGuardedByTheSharedObjectsOwnMonitor() throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        Counter shared = new Counter();
        Runnable increment = () -> {
            synchronized (shared) {
                detector.recordFieldRead(shared, "value");
                shared.value++;
                detector.recordFieldWrite(shared, "value");
            }
        };
        onTwoThreads(increment, increment);

        assertFalse(detector.analyze().hasIssues(),
                "Every access held the shared object's own monitor, so the accesses are "
                        + "mutually excluded and ordered by it; firing here would flag the "
                        + "most common correct guarding idiom in Java");
    }

    // ---- AtomicityValidator ----

    @Test
    @DisplayName("atomicity: unsynchronized read-modify-write fires (true positive)")
    void atomicityValidatorFiresOnUnsynchronizedReadModifyWrite() throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        Counter shared = new Counter();
        Runnable readModifyWrite = () -> {
            validator.recordFieldAccess("balance", shared.value, false);
            shared.value++;
            validator.recordFieldAccess("balance", shared.value, true);
        };
        onTwoThreads(readModifyWrite, readModifyWrite);

        assertTrue(validator.analyze().hasIssues(),
                "Mixed read/write access to one field from two threads is the "
                        + "check-then-act window this validator exists to flag");
    }

    @Test
    @DisplayName("atomicity: the externally-locked twin fires identically (pinned false positive)")
    void atomicityValidatorFiresOnTheSynchronizedTwinToo() throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        Counter shared = new Counter();
        Object lock = new Object();
        Runnable readModifyWrite = () -> {
            synchronized (lock) {
                validator.recordFieldAccess("balance", shared.value, false);
                shared.value++;
                validator.recordFieldAccess("balance", shared.value, true);
            }
        };
        onTwoThreads(readModifyWrite, readModifyWrite);

        assertTrue(validator.analyze().hasIssues(),
                "PINNED FALSE POSITIVE: the read-modify-write is atomic under the lock, but "
                        + "nothing here lets the validator know that. The guard is a private "
                        + "lock object rather than the owner's monitor, and this call site uses "
                        + "the overload that names no owner at all - which is also what the "
                        + "agent-fed path uses, since weaving captures qualified field names but "
                        + "no object reference. recordFieldAccessOn closes the owner's-monitor "
                        + "case (see the two tests below); an external lock stays invisible. If "
                        + "this went silent, flip the assertion and update "
                        + "detector-accuracy-eval.md");
    }

    @Test
    @DisplayName("atomicity: a declared external lock is recognised (the pinned FP above, closed)")
    void atomicityValidatorIsSilentWhenOneDeclaredLockGuardsEveryAccess()
            throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        Counter shared = new Counter();
        ReentrantLock lock = new ReentrantLock();
        Runnable readModifyWrite = () -> {
            try (var held = AsyncTestContext.holdingLock(lock)) {
                lock.lock();
                try {
                    validator.recordFieldAccessOn(shared, "balance", shared.value, false);
                    shared.value++;
                    validator.recordFieldAccessOn(shared, "balance", shared.value, true);
                } finally {
                    lock.unlock();
                }
            }
        };
        onTwoThreads(readModifyWrite, readModifyWrite);

        assertFalse(validator.analyze().hasIssues(),
                "Same compound operation as the test above, and the same kind of external lock. "
                        + "The difference is that this one is declared, so it enters the field's "
                        + "lockset and the intersection across both threads is that lock. A "
                        + "read-modify-write serialised by one lock is atomic, and reporting it "
                        + "would be reporting the fix");
    }

    @Test
    @DisplayName("atomicity: two threads on different declared locks is still a race")
    void atomicityValidatorStillFiresWhenTheTwoThreadsTakeDifferentLocks()
            throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        Counter shared = new Counter();
        ReentrantLock first = new ReentrantLock();
        ReentrantLock second = new ReentrantLock();
        AtomicBoolean useFirst = new AtomicBoolean(true);
        Runnable readModifyWrite = () -> {
            // An explicit toggle, not the thread name: default names are "Thread-N" with N
            // counting across the whole JVM, so keying on them makes the test order-dependent.
            ReentrantLock mine = useFirst.getAndSet(false) ? first : second;
            try (var held = AsyncTestContext.holdingLock(mine)) {
                mine.lock();
                try {
                    validator.recordFieldAccessOn(shared, "balance", shared.value, false);
                    shared.value++;
                    validator.recordFieldAccessOn(shared, "balance", shared.value, true);
                } finally {
                    mine.unlock();
                }
            }
        };
        onTwoThreads(readModifyWrite, readModifyWrite);

        assertTrue(validator.analyze().hasIssues(),
                "Both threads held a lock, but not the same one, so neither excludes the other "
                        + "and the read-modify-write is exactly as broken as with no lock. The "
                        + "intersection of the two locksets is empty, which is the whole reason "
                        + "the model is an intersection rather than a per-access boolean");
    }

    @Test
    @DisplayName("atomicity: owner-aware recording, guarded on the owner's monitor, is silent")
    void atomicityValidatorIsSilentWhenTheOwnersOwnMonitorGuardedEveryAccess()
            throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        Counter shared = new Counter();
        Runnable readModifyWrite = () -> {
            synchronized (shared) {
                validator.recordFieldAccessOn(shared, "balance", shared.value, false);
                shared.value++;
                validator.recordFieldAccessOn(shared, "balance", shared.value, true);
            }
        };
        onTwoThreads(readModifyWrite, readModifyWrite);

        assertFalse(validator.analyze().hasIssues(),
                "This is the same compound operation as the two tests above, guarded by the "
                        + "owner's own monitor and recorded through the overload that names the "
                        + "owner. The validator can probe that lock, so correct code must produce "
                        + "no finding - otherwise recordFieldAccessOn buys nothing and the fix "
                        + "still looks as broken as the bug");
    }

    @Test
    @DisplayName("atomicity: owner-aware recording with no lock held still fires")
    void atomicityValidatorStillFiresWhenTheOwnerIsKnownButNoLockIsHeld()
            throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        Counter shared = new Counter();
        Runnable readModifyWrite = () -> {
            validator.recordFieldAccessOn(shared, "balance", shared.value, false);
            shared.value++;
            validator.recordFieldAccessOn(shared, "balance", shared.value, true);
        };
        onTwoThreads(readModifyWrite, readModifyWrite);

        assertTrue(validator.analyze().hasIssues(),
                "The owner is known here and no lock is held on it, which is the genuine race. "
                        + "Naming the owner must not turn the detector off - if this goes silent, "
                        + "the guard probe is answering true when no monitor is held");
    }

    @Test
    @DisplayName("atomicity: agent-fed path intersects registered locksets across {A, B} and {A}")
    void atomicityValidatorIntersectsAgentFedLocksetsWhenOneThreadHoldsAnExtraLock()
            throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        Counter shared = new Counter();
        int id = System.identityHashCode(shared);
        ReentrantLock lockA = new ReentrantLock();
        ReentrantLock lockB = new ReentrantLock();
        Runnable withBoth = () -> {
            long tid = Thread.currentThread().threadId();
            try (var heldA = AsyncTestContext.holdingLock(lockA);
                 var heldB = AsyncTestContext.holdingLock(lockB)) {
                validator.recordFieldAccessUnderLocks("balance", shared.value, false, tid,
                        HeldLocks.lockFingerprint(false), 0, 0, false, Integer.MIN_VALUE, id, 0,
                        shared, null, 0L);
                shared.value++;
                validator.recordFieldAccessUnderLocks("balance", shared.value, true, tid,
                        HeldLocks.lockFingerprint(true), 0, 0, false, Integer.MIN_VALUE, id, 0,
                        shared, null, 0L);
            }
        };
        Runnable withAOnly = () -> {
            long tid = Thread.currentThread().threadId();
            try (var heldA = AsyncTestContext.holdingLock(lockA)) {
                validator.recordFieldAccessUnderLocks("balance", shared.value, false, tid,
                        HeldLocks.lockFingerprint(false), 0, 0, false, Integer.MIN_VALUE, id, 0,
                        shared, null, 0L);
                shared.value++;
                validator.recordFieldAccessUnderLocks("balance", shared.value, true, tid,
                        HeldLocks.lockFingerprint(true), 0, 0, false, Integer.MIN_VALUE, id, 0,
                        shared, null, 0L);
            }
        };
        onTwoThreads(withBoth, withAOnly);

        assertFalse(validator.analyze().hasIssues(),
                "Lock A covers every access on both threads; holding an extra lock B on one "
                        + "path must not collapse the agent-fed lockset intersection");
    }

    @Test
    @DisplayName("atomicity: mixed owner-aware and agent-fed accesses intersect their locksets")
    void atomicityValidatorIntersectsOwnerAwareAndAgentFedLocksets()
            throws InterruptedException {
        Counter shared = new Counter();
        int id = System.identityHashCode(shared);
        ReentrantLock lockA = new ReentrantLock();
        ReentrantLock lockB = new ReentrantLock();

        AtomicityValidator disjoint = new AtomicityValidator();
        onTwoThreads(
                () -> {
                    try (var heldA = AsyncTestContext.holdingLock(lockA)) {
                        disjoint.recordFieldAccessOn(shared, "balance", shared.value, false);
                        disjoint.recordFieldAccessOn(shared, "balance", shared.value + 1, true);
                    }
                },
                () -> {
                    long tid = Thread.currentThread().threadId();
                    try (var heldB = AsyncTestContext.holdingLock(lockB)) {
                        disjoint.recordFieldAccessUnderLocks("balance", shared.value, false, tid,
                                HeldLocks.lockFingerprint(false), 0, 0, false, Integer.MIN_VALUE,
                                id, 0, shared, null, 0L);
                        disjoint.recordFieldAccessUnderLocks("balance", shared.value + 1, true, tid,
                                HeldLocks.lockFingerprint(true), 0, 0, false, Integer.MIN_VALUE,
                                id, 0, shared, null, 0L);
                    }
                });

        assertTrue(disjoint.analyze().hasIssues(),
                "One thread recorded through recordFieldAccessOn under lock A and the other "
                        + "through recordFieldAccessUnderLocks under lock B; disjoint locks "
                        + "across the two models exclude nothing and must fire");

        AtomicityValidator guarded = new AtomicityValidator();
        onTwoThreads(
                () -> {
                    try (var heldA = AsyncTestContext.holdingLock(lockA)) {
                        guarded.recordFieldAccessOn(shared, "balance", shared.value, false);
                        guarded.recordFieldAccessOn(shared, "balance", shared.value + 1, true);
                    }
                },
                () -> {
                    long tid = Thread.currentThread().threadId();
                    try (var heldA = AsyncTestContext.holdingLock(lockA);
                         var heldB = AsyncTestContext.holdingLock(lockB)) {
                        guarded.recordFieldAccessUnderLocks("balance", shared.value, false, tid,
                                HeldLocks.lockFingerprint(false), 0, 0, false, Integer.MIN_VALUE,
                                id, 0, shared, null, 0L);
                        guarded.recordFieldAccessUnderLocks("balance", shared.value + 1, true, tid,
                                HeldLocks.lockFingerprint(true), 0, 0, false, Integer.MIN_VALUE,
                                id, 0, shared, null, 0L);
                    }
                });

        assertFalse(guarded.analyze().hasIssues(),
                "Both threads held lock A across the owner-aware and agent-fed paths, so the "
                        + "intersection across the two models is lock A and must stay silent");
    }

    // ---- AtomicityValidator, agent-path rules: #311, #312, #313 ----
    //
    // These drive the ten-argument agent overload directly, with explicit thread ids and raw
    // lock fingerprints, because the rules under test are about the order of accesses. Real
    // threads would make the recorded order nondeterministic and these assertions flaky; the
    // validator only ever sees the recorded stream, and this is the same stream the telemetry
    // drain delivers. A fingerprint nobody registered is one opaque lock: the same value twice
    // is the same lock, two values are two locks, which is all these shapes need.

    private static final long NO_LOCKS = 0L;
    private static final long WRITE_LOCK = 0x1111L;
    private static final long OTHER_LOCK = 0x2222L;

    private static void agentAccess(AtomicityValidator validator, String field, boolean write,
                                    long threadId, long fingerprint, int identity) {
        validator.recordFieldAccessUnderLocks(field, null, write, threadId, fingerprint, 0, 0,
                false, Integer.MIN_VALUE, identity);
    }

    /**
     * A write that stores a named reference, so the value evidence #326 added is exercised.
     *
     * @param validator      the validator under test
     * @param field          the field written
     * @param threadId       the writing thread
     * @param identity       identity of the object the field belongs to
     * @param storedIdentity identity of the reference stored, as the weaver would report it
     */
    private static void agentStore(AtomicityValidator validator, String field, long threadId,
                                   int identity, int storedIdentity) {
        validator.recordFieldAccessUnderLocks(field, null, true, threadId, NO_LOCKS, 0, 0,
                false, Integer.MIN_VALUE, identity, storedIdentity);
    }

    @Test
    @DisplayName("atomicity: a hint read re-read under the write lock is silent (#311)")
    void atomicityHintReadsReReadUnderTheWriteLockAreSilent() {
        AtomicityValidator validator = new AtomicityValidator();
        // Publish the receiver first, so both threads' patterns below are post-construction.
        agentAccess(validator, "segment.resizeThreshold", false, 1, NO_LOCKS, 77);
        agentAccess(validator, "segment.resizeThreshold", false, 2, NO_LOCKS, 77);
        for (long thread = 1; thread <= 2; thread++) {
            agentAccess(validator, "segment.resizeThreshold", false, thread, NO_LOCKS, 77);
            agentAccess(validator, "segment.resizeThreshold", false, thread, WRITE_LOCK, 77);
            agentAccess(validator, "segment.resizeThreshold", true, thread, WRITE_LOCK, 77);
        }
        assertFalse(validator.analyze().hasIssues(),
                "Every write held the same lock and the unlocked read was re-established under "
                        + "that lock by the same thread in the same round before anything acted "
                        + "on it. That is the safe half of double-checked locking - spring's "
                        + "resizeThreshold hint - and reporting it reports the idiom, not a bug");
    }

    /**
     * Two threads each increment one plain field under {@code firstLock} and {@code secondLock}, and
     * the calling thread then reads it with no lock, after joining them when {@code joined} says so.
     */
    private static AtomicityValidator lockedWritesThenAPlainRead(long firstLock, long secondLock,
                                                                 boolean joined)
            throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        long[] locks = {firstLock, secondLock};
        HappensBefore.Stamp[] finished = new HappensBefore.Stamp[2];
        for (int i = 0; i < 2; i++) {
            int worker = i;
            Thread thread = new Thread(() -> {
                long self = Thread.currentThread().threadId();
                agentAccess(validator, "ledger.balance", false, self, locks[worker], 83);
                agentAccess(validator, "ledger.balance", true, self, locks[worker], 83);
                finished[worker] = HappensBefore.handOff();
            });
            thread.start();
            thread.join();
        }
        if (joined) {
            HappensBefore.receive(finished[0]);
            HappensBefore.receive(finished[1]);
        }
        agentAccess(validator, "ledger.balance", false, Thread.currentThread().threadId(), NO_LOCKS, 83);
        return validator;
    }

    @Test
    @DisplayName("atomicity: locked writes then a plain read after the join is silent")
    void atomicityStaysSilentOnLockedWritesThenAReadAfterTheJoin() throws InterruptedException {
        assertFalse(lockedWritesThenAPlainRead(WRITE_LOCK, WRITE_LOCK, true).analyze().hasIssues(),
                "the writes exclude each other by the lock and the join orders the read after both, "
                        + "so every conflicting pair is covered, each by one or the other");
    }

    @Test
    @DisplayName("atomicity: the same read with no join still fires")
    void atomicityFiresOnLockedWritesThenAnUnorderedPlainRead() throws InterruptedException {
        assertTrue(lockedWritesThenAPlainRead(WRITE_LOCK, WRITE_LOCK, false).analyze().hasIssues(),
                "nothing orders the read after the writes and it holds no lock");
    }

    @Test
    @DisplayName("atomicity: writes under two locks still fire, whatever orders the read")
    void atomicityFiresOnWritesUnderTwoLocksBeforeAJoin() throws InterruptedException {
        assertTrue(lockedWritesThenAPlainRead(WRITE_LOCK, WRITE_LOCK + 1, true).analyze().hasIssues(),
                "the join covers the read, and nothing covers the two writes");
    }

    /** One access of double-checked locking on a field that stores {@code stored} (#1154). */
    private static void lazyAccess(AtomicityValidator validator, boolean write, long thread,
                                   long fingerprint, boolean volatileField, int stored) {
        validator.recordFieldAccessUnderLocks("holder.instance", null, write, thread, fingerprint,
                0, 0, volatileField, Integer.MIN_VALUE, 79, stored);
    }

    /** Two threads check, take the lock, recheck and store; the second then reads it unlocked. */
    private static void doubleCheckedLocking(AtomicityValidator validator, boolean volatileField) {
        for (long thread = 1; thread <= 2; thread++) {
            lazyAccess(validator, false, thread, NO_LOCKS, volatileField, 0);
            lazyAccess(validator, false, thread, WRITE_LOCK, volatileField, 0);
            lazyAccess(validator, true, thread, WRITE_LOCK, volatileField, 4100 + (int) thread);
        }
    }

    @Test
    @DisplayName("atomicity: double-checked locking on a plain reference fires (#1154)")
    void atomicityFiresOnDoubleCheckedLockingWithoutVolatile() {
        AtomicityValidator validator = new AtomicityValidator();
        doubleCheckedLocking(validator, false);
        assertTrue(validator.analyze().hasIssues(),
                "A plain reference read outside the lock can hand a reader a partly built object "
                        + "whatever the recheck under the lock found, so the confirming read "
                        + "that excuses a plain int hint must not excuse a stored reference");
    }

    @Test
    @DisplayName("atomicity: double-checked locking on a volatile reference stays silent (#1154)")
    void atomicityStaysSilentOnDoubleCheckedLockingWithVolatile() {
        AtomicityValidator validator = new AtomicityValidator();
        doubleCheckedLocking(validator, true);
        assertFalse(validator.analyze().hasIssues(),
                "The same accesses on a volatile field are the correct idiom");
    }

    @Test
    @DisplayName("atomicity: an unlocked read never re-read under the lock still fires (#311)")
    void atomicityStillFiresWhenTheUnlockedReadIsTheOnlyRead() {
        AtomicityValidator validator = new AtomicityValidator();
        agentAccess(validator, "cache.threshold", false, 1, NO_LOCKS, 78);
        agentAccess(validator, "cache.threshold", false, 2, NO_LOCKS, 78);
        for (long thread = 1; thread <= 2; thread++) {
            agentAccess(validator, "cache.threshold", false, thread, NO_LOCKS, 78);
            agentAccess(validator, "cache.threshold", true, thread, WRITE_LOCK, 78);
        }
        assertTrue(validator.analyze().hasIssues(),
                "The unlocked read is the only read: nothing re-establishes the value under the "
                        + "lock the writes agree on, so the hint is the decision and the TOCTOU "
                        + "window is real. The #311 rule must not retract this");
    }

    @Test
    @DisplayName("atomicity: a re-read under some other lock still fires (#311)")
    void atomicityStillFiresWhenTheReReadIsUnderALockTheWritesDoNotHold() {
        AtomicityValidator validator = new AtomicityValidator();
        agentAccess(validator, "cache.limit", false, 1, NO_LOCKS, 79);
        agentAccess(validator, "cache.limit", false, 2, NO_LOCKS, 79);
        for (long thread = 1; thread <= 2; thread++) {
            agentAccess(validator, "cache.limit", false, thread, NO_LOCKS, 79);
            agentAccess(validator, "cache.limit", false, thread, OTHER_LOCK, 79);
            agentAccess(validator, "cache.limit", true, thread, WRITE_LOCK, 79);
        }
        assertTrue(validator.analyze().hasIssues(),
                "The later read holds a lock, but not one the writes hold, so it excludes no "
                        + "writer and confirms nothing. Only a re-read under a lock that covers "
                        + "the writes turns the unlocked read into a hint");
    }

    @Test
    @DisplayName("atomicity: construction writes are not raced against later readers (#312)")
    void atomicityConstructionWritesAreNotRacedAgainstLaterReaders() {
        AtomicityValidator validator = new AtomicityValidator();
        // The builder writes while no other thread can reach the receiver, under its own lock -
        // netty builds a chunk's metadata under the arena lock and serves it under the chunk's.
        // The reads keep coming in later rounds: that corroboration is what licenses the excuse,
        // and the single-round variant of this stream is pinned as still firing by
        // LocksetIntersectionTest.disjointLocksStillReport.
        validator.markInvocationStart();
        agentAccess(validator, "chunk.mask", true, 1, WRITE_LOCK, 88);
        agentAccess(validator, "chunk.mask", true, 1, WRITE_LOCK, 88);
        agentAccess(validator, "chunk.mask", false, 2, OTHER_LOCK, 88);
        agentAccess(validator, "chunk.mask", false, 3, OTHER_LOCK, 88);
        validator.markInvocationStart();
        agentAccess(validator, "chunk.mask", false, 1, OTHER_LOCK, 88);
        agentAccess(validator, "chunk.mask", false, 2, OTHER_LOCK, 88);
        assertFalse(validator.analyze().hasIssues(),
                "Both writes happened while the receiver was reachable only from the thread "
                        + "building it, and every post-publication access is a read under one "
                        + "shared lock, across rounds the harness orders. Intersecting "
                        + "construction locks against post-publication locks is how an unshared "
                        + "write turns into a finding, which is the #312 false positive");
    }

    @Test
    @DisplayName("atomicity: a writer that keeps writing after publication still fires (#312)")
    void atomicityStillFiresWhenWritesContinueAfterPublication() {
        AtomicityValidator validator = new AtomicityValidator();
        // Corroborated hand-off shape in every other respect - rounds of reads follow - but the
        // builder writes once more after the receiver escaped, and that write holds nothing.
        validator.markInvocationStart();
        agentAccess(validator, "node.next", true, 1, WRITE_LOCK, 89);
        agentAccess(validator, "node.next", false, 2, NO_LOCKS, 89);
        agentAccess(validator, "node.next", true, 1, NO_LOCKS, 89);
        validator.markInvocationStart();
        agentAccess(validator, "node.next", false, 2, NO_LOCKS, 89);
        validator.markInvocationStart();
        agentAccess(validator, "node.next", false, 2, NO_LOCKS, 89);
        assertTrue(validator.analyze().hasIssues(),
                "The receiver escaped - another thread has read it - and the builder wrote again "
                        + "with no lock. Excusing that would excuse every race that starts one "
                        + "access after publication; the exclusive phase must end permanently at "
                        + "the first foreign access");
    }

    // ---- AtomicityValidator, ownership transfer: #555 ----
    //
    // An object taken out of a queue or an atomic slot is exclusive to the thread that took it,
    // the way a receiver under construction is exclusive to its builder. netty's adaptive
    // allocator moves a chunk between magazines that way: under one magazine's lock, then taken
    // from the shared cache or the next-in-line slot, then under another magazine's lock, or with
    // no lock at all by a thread that took it with getAndSet. The lock changes; the exclusion
    // never lapses.

    private static final long THIRD_LOCK = 0x3333L;

    @Test
    @DisplayName("atomicity: a receiver that moves between locks through a take is silent (#555)")
    void atomicityLockMigrationThroughATakeIsSilent() {
        AtomicityValidator validator = new AtomicityValidator();
        migrateBetweenLocks(validator, 90, true);
        assertFalse(validator.analyze().hasIssues(),
                "Every access held a lock. The lock changed once, at a point where one thread "
                        + "took the receiver out of a queue, and every access in each ownership "
                        + "generation agrees on its lock. That is netty's chunk leaving one "
                        + "magazine and joining another; the empty intersection across the whole "
                        + "run is an artefact of intersecting across the hand-off");
    }

    @Test
    @DisplayName("atomicity: the same lock change with no take still fires (#555)")
    void atomicityLockChangeWithoutATakeStillFires() {
        AtomicityValidator validator = new AtomicityValidator();
        migrateBetweenLocks(validator, 91, false);
        assertTrue(validator.analyze().hasIssues(),
                "Identical accesses, but nothing took the receiver: the lock simply changed, and "
                        + "two locks that never intersect protect nothing against each other. "
                        + "Only an observed take may start a new ownership generation");
    }

    @Test
    @DisplayName("atomicity: unlocked use by whoever took the receiver atomically is silent (#555)")
    void atomicityUnlockedUseAfterAnAtomicTakeIsSilent() {
        AtomicityValidator validator = new AtomicityValidator();
        takeAndUseUnlocked(validator, 92, true);
        assertFalse(validator.analyze().hasIssues(),
                "Each thread took the receiver with an atomic getAndSet before touching it and "
                        + "touched it with no lock. Nothing else could reach it between the take "
                        + "and the hand-back, which is netty's allocateWithoutLock path; the "
                        + "take, not a lock, is what excludes the other threads");
    }

    @Test
    @DisplayName("atomicity: an object built without a lock and then handed off by takes is silent (#555)")
    void atomicityUnlockedConstructionFollowedByTakesIsSilent() {
        AtomicityValidator validator = new AtomicityValidator();
        String field = "buffer.writerIndex";
        long thread = 1;
        // netty's pooled buffer: the recycler's first user builds it with no lock, then every later
        // user takes it out of the recycler's queue before touching it. No access after the
        // builder's is anything but a taker's own.
        validator.markInvocationStart();
        agentAccess(validator, field, true, thread, NO_LOCKS, 96);
        agentAccess(validator, field, false, thread, NO_LOCKS, 96);
        for (int round = 0; round < 3; round++) {
            validator.markInvocationStart();
            for (int user = 0; user < 2; user++) {
                thread++;
                validator.recordOwnershipTaken(96, thread);
                agentAccess(validator, field, true, thread, WRITE_LOCK, 96);
                agentAccess(validator, field, true, thread, NO_LOCKS, 96);
            }
        }
        assertFalse(validator.analyze().hasIssues(),
                "The builder's accesses came before anyone else's, and the object then only ever "
                        + "moved through observed takes. The take corroborates the hand-off the "
                        + "construction phase assumed, the way later rounds do for #312");
    }

    @Test
    @DisplayName("atomicity: unlocked use with no take still fires (#555)")
    void atomicityUnlockedUseWithoutATakeStillFires() {
        AtomicityValidator validator = new AtomicityValidator();
        takeAndUseUnlocked(validator, 93, false);
        assertTrue(validator.analyze().hasIssues(),
                "The same unlocked reads and writes from several threads with no take in "
                        + "between is the plain race, and must keep reporting");
    }

    @Test
    @DisplayName("atomicity: a thread that uses a taken receiver without taking it still fires (#555)")
    void atomicityAccessByAThreadThatDidNotTakeTheReceiverStillFires() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        agentAccess(validator, "chunk.allocated", true, 1, WRITE_LOCK, 94);
        validator.recordOwnershipTaken(94, 2);
        agentAccess(validator, "chunk.allocated", false, 2, NO_LOCKS, 94);
        agentAccess(validator, "chunk.allocated", true, 2, NO_LOCKS, 94);
        // Thread 3 kept a reference from before the take and writes through it, unlocked.
        agentAccess(validator, "chunk.allocated", true, 3, NO_LOCKS, 94);
        agentAccess(validator, "chunk.allocated", false, 2, NO_LOCKS, 94);
        agentAccess(validator, "chunk.allocated", true, 2, NO_LOCKS, 94);
        validator.markInvocationStart();
        agentAccess(validator, "chunk.allocated", true, 3, NO_LOCKS, 94);
        agentAccess(validator, "chunk.allocated", true, 2, NO_LOCKS, 94);
        assertTrue(validator.analyze().hasIssues(),
                "Thread 2 took the receiver, but thread 3 wrote to it anyway through a reference "
                        + "it already held, with no lock. A take excludes only the threads that "
                        + "go through the slot; the first access by anyone else ends the "
                        + "exclusion exactly as it ends construction");
    }

    @Test
    @DisplayName("atomicity: locks that disagree inside one ownership generation still fire (#555)")
    void atomicityDisagreeingLocksWithinOneGenerationStillFire() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        agentAccess(validator, "chunk.allocated", true, 1, WRITE_LOCK, 95);
        agentAccess(validator, "chunk.allocated", false, 2, WRITE_LOCK, 95);
        validator.recordOwnershipTaken(95, 3);
        agentAccess(validator, "chunk.allocated", true, 3, OTHER_LOCK, 95);
        agentAccess(validator, "chunk.allocated", true, 4, THIRD_LOCK, 95);
        agentAccess(validator, "chunk.allocated", false, 3, OTHER_LOCK, 95);
        validator.markInvocationStart();
        agentAccess(validator, "chunk.allocated", true, 4, THIRD_LOCK, 95);
        agentAccess(validator, "chunk.allocated", true, 3, OTHER_LOCK, 95);
        assertTrue(validator.analyze().hasIssues(),
                "After the take, threads 3 and 4 both write under locks that never intersect. "
                        + "A take licenses a new lock for the new owner, not two locks at once");
    }

    @Test
    @DisplayName("atomicity: an alias that writes after the taker's last access still fires (#559)")
    void atomicityAliasWritingAfterTheTakersLastAccessStillFires() {
        AtomicityValidator validator = new AtomicityValidator();
        takeThenMaybeAliasWriteLast(validator, 97, true);
        assertTrue(validator.analyze().hasIssues(),
                "Thread 99 kept a reference from before each take and wrote through it, under a "
                        + "lock of its own, after the taker's last access in a generation no later "
                        + "take closed. In drain order the alias comes after every taker access, so "
                        + "each of those stayed marked exclusive and the alias write agreed with "
                        + "nothing but itself. The taker's accesses are only exclusive while no one "
                        + "else can reach the object, and the alias shows someone could");
    }

    @Test
    @DisplayName("atomicity: the same takes with no alias stay silent (#559)")
    void atomicityTakesWithNoAliasStaySilent() {
        AtomicityValidator validator = new AtomicityValidator();
        takeThenMaybeAliasWriteLast(validator, 98, false);
        assertFalse(validator.analyze().hasIssues(),
                "The identical takes and unlocked taker accesses, and no thread that kept a "
                        + "reference: each owner had the object to itself. Withdrawing the take's "
                        + "exclusivity must need another thread's access, not the take alone");
    }

    @Test
    @DisplayName("atomicity: an alias inside a generation a later take closed fires (#559, #630)")
    void atomicityAliasInAGenerationALaterTakeClosedFires() {
        AtomicityValidator validator = new AtomicityValidator();
        String field = "chunk.allocated";
        validator.markInvocationStart();
        agentAccess(validator, field, true, 1, WRITE_LOCK, 90);
        validator.recordOwnershipTaken(90, 2);
        agentAccess(validator, field, true, 2, NO_LOCKS, 90);
        agentAccess(validator, field, true, 3, OTHER_LOCK, 90);
        validator.recordOwnershipTaken(90, 4);
        agentAccess(validator, field, true, 4, NO_LOCKS, 90);
        validator.markInvocationStart();
        validator.recordOwnershipTaken(90, 5);
        agentAccess(validator, field, true, 5, NO_LOCKS, 90);
        assertTrue(validator.analyze().hasIssues(),
                "Thread 3 was neither generation 1's taker (thread 2) nor its previous owner (thread 1); "
                        + "its alias access withdraws exclusivity even though a later take closed the generation (#630)");
    }

    @Test
    @DisplayName("atomicity: a late-published access by the previous owner in a closed generation stays silent (#630)")
    void atomicityLateAccessByPreviousOwnerInClosedGenerationStaysSilent() {
        AtomicityValidator validator = new AtomicityValidator();
        String field = "chunk.allocated";
        validator.markInvocationStart();
        agentAccess(validator, field, true, 1, WRITE_LOCK, 90);
        validator.recordOwnershipTaken(90, 2);
        agentAccess(validator, field, true, 2, NO_LOCKS, 90);
        // Late-published access from thread 1 (the previous owner) during handoff:
        agentAccess(validator, field, true, 1, WRITE_LOCK, 90);
        validator.recordOwnershipTaken(90, 4);
        agentAccess(validator, field, true, 4, NO_LOCKS, 90);
        validator.markInvocationStart();
        validator.recordOwnershipTaken(90, 5);
        agentAccess(validator, field, true, 5, NO_LOCKS, 90);
        assertFalse(validator.analyze().hasIssues(),
                "Thread 1 was the previous owner handing off to thread 2; in a closed generation, "
                        + "a late-published access by the previous owner does not withdraw exclusivity (#557, #630)");
    }

    @Test
    @DisplayName("atomicity: the previous owner's access drained after the take stays silent (#557, #630)")
    void atomicityPreviousOwnerAccessDrainedAfterTheTakeStaysSilent() {
        AtomicityValidator validator = new AtomicityValidator();
        String field = "chunk.allocated";
        validator.markInvocationStart();
        validator.recordOwnershipTaken(90, 2);
        agentAccess(validator, field, true, 2, NO_LOCKS, 90);
        // Thread 1 offered the chunk and wrote it under its lock before the take, but its event
        // drained after the take, so the stream never saw thread 1 own generation 0.
        agentAccess(validator, field, true, 1, WRITE_LOCK, 90);
        validator.recordOwnershipTaken(90, 4);
        agentAccess(validator, field, true, 4, NO_LOCKS, 90);
        validator.markInvocationStart();
        validator.recordOwnershipTaken(90, 5);
        agentAccess(validator, field, true, 5, NO_LOCKS, 90);
        assertFalse(validator.analyze().hasIssues(),
                "The late-published hand-off above, drained in the other order: a take seen before "
                        + "any access leaves generation 0's owner unknown, and an unknown predecessor "
                        + "must not turn the offerer's write into an alias. Generation 1's taker is "
                        + "not generation 0's owner either");
    }

    @Test
    @DisplayName("atomicity: an alias in the first generation of an object offered to the queue it was taken from fires (#630)")
    void atomicityAliasAfterAnObservedOfferAndATakeFirstFires() {
        AtomicityValidator validator = new AtomicityValidator();
        offerThenTakeFirst(validator, 7, 3);
        assertTrue(validator.analyze().hasIssues(),
                "Thread 1 offered the chunk to queue 7 and thread 2 polled it from queue 7, before "
                        + "any access to the chunk was drained. The offer names the owner of "
                        + "generation 0, so thread 3, which neither offered nor took the chunk, "
                        + "wrote through an alias under a lock thread 2 never held");
    }

    @Test
    @DisplayName("atomicity: a late write by the offerer in the first generation of an offered object stays silent (#557, #630)")
    void atomicityOfferersLateWriteAfterATakeFirstStaysSilent() {
        AtomicityValidator validator = new AtomicityValidator();
        offerThenTakeFirst(validator, 7, 1);
        assertFalse(validator.analyze().hasIssues(),
                "The same stream, but the write drained after the take comes from thread 1, the "
                        + "thread that offered the chunk: a late-published hand-off access, which "
                        + "#557 keeps silent");
    }

    @Test
    @DisplayName("atomicity: an offer to another container does not name the owner of a take-first generation (#630)")
    void atomicityOfferToAnotherContainerKeepsTheTakeFirstExcuse() {
        AtomicityValidator validator = new AtomicityValidator();
        offerThenTakeFirst(validator, 8, 3);
        assertFalse(validator.analyze().hasIssues(),
                "The alias stream, but the chunk was offered to queue 8 and taken out of queue 7. "
                        + "Who put it where it was taken from is not in the stream, so the #557 "
                        + "excuse still covers every thread there: silence, not a guessed owner");
    }

    /**
     * An offer of identity 90 to {@code offeredTo} by thread 1, a take out of container 7 by
     * thread 2 drained before any access, the unlocked write of thread 2, a write by
     * {@code lateWriter} under its own lock, then two more takes.
     */
    private static void offerThenTakeFirst(AtomicityValidator validator, int offeredTo,
                                           long lateWriter) {
        String field = "chunk.allocated";
        validator.markInvocationStart();
        validator.recordOwnershipOffered(90, offeredTo, 1);
        validator.recordOwnershipTaken(90, 7, 2);
        agentAccess(validator, field, true, 2, NO_LOCKS, 90);
        agentAccess(validator, field, true, lateWriter, WRITE_LOCK, 90);
        validator.recordOwnershipTaken(90, 7, 4);
        agentAccess(validator, field, true, 4, NO_LOCKS, 90);
        validator.markInvocationStart();
        validator.recordOwnershipTaken(90, 7, 5);
        agentAccess(validator, field, true, 5, NO_LOCKS, 90);
    }

    @Test
    @DisplayName("atomicity: an offer the queue was later drained of does not name the owner of a take-first generation (#664)")
    void atomicityStaleOfferDroppedByADrainKeepsTheTakeFirstExcuse() {
        AtomicityValidator validator = new AtomicityValidator();
        String field = "chunk.allocated";
        validator.markInvocationStart();
        validator.recordOwnershipOffered(90, 7, 1);
        // Thread 3 drains queue 7 and puts the chunk back through a call nothing observes.
        validator.recordContainerDrained(7, 3);
        takeFirstThenLateWrite(validator, field, 3);
        assertFalse(validator.analyze().hasIssues(),
                "Thread 1's offer went out with the drain; the chunk polled by thread 2 was put "
                        + "back by thread 3, so thread 3's late write is a hand-off. A stale offer "
                        + "naming thread 1 would make it an alias: the over-report #664 describes");
    }

    @Test
    @DisplayName("atomicity: an offer recorded after a drain still names the owner of a take-first generation (#664)")
    void atomicityOfferAfterADrainStillNamesTheOwner() {
        AtomicityValidator validator = new AtomicityValidator();
        String field = "chunk.allocated";
        validator.markInvocationStart();
        validator.recordOwnershipOffered(90, 7, 1);
        validator.recordContainerDrained(7, 3);
        validator.recordOwnershipOffered(90, 7, 1);
        takeFirstThenLateWrite(validator, field, 3);
        assertTrue(validator.analyze().hasIssues(),
                "Thread 1 offered the chunk again after the drain, so it owns generation 0 and "
                        + "thread 3, which neither offered nor took it, wrote through an alias. A "
                        + "drain drops the offers before it, not the ones after");
    }

    @Test
    @DisplayName("atomicity: draining another container keeps the offer (#664)")
    void atomicityDrainOfAnotherContainerKeepsTheOffer() {
        AtomicityValidator validator = new AtomicityValidator();
        String field = "chunk.allocated";
        validator.markInvocationStart();
        validator.recordOwnershipOffered(90, 7, 1);
        validator.recordContainerDrained(8, 3);
        takeFirstThenLateWrite(validator, field, 3);
        assertTrue(validator.analyze().hasIssues(),
                "Queue 8 was drained, not queue 7: thread 1's offer into queue 7 still names "
                        + "generation 0's owner, and thread 3's write is an alias");
    }

    @Test
    @DisplayName("atomicity: an offer consumed by an observed take does not outlive it when the element is put back (#664)")
    void atomicityOfferConsumedByAnObservedTakeKeepsTheReAddersWriteSilent() {
        AtomicityValidator validator = new AtomicityValidator();
        String field = "chunk.allocated";
        validator.markInvocationStart();
        validator.recordOwnershipOffered(90, 7, 1);
        // The woven BlockingQueue.take: thread 3 takes the chunk and puts it back unobserved.
        validator.recordOwnershipTaken(90, 7, 3);
        takeFirstThenLateWrite(validator, field, 3);
        assertFalse(validator.analyze().hasIssues(),
                "Thread 3 took generation 1 and put the chunk back; thread 2 took generation 2, "
                        + "so thread 3 owned the generation before and its late write is a hand-off");
    }

    @Test
    @DisplayName("atomicity: after an observed take and put-back, a third thread's write still fires (#664)")
    void atomicityAliasAfterAnObservedTakeAndPutBackFires() {
        AtomicityValidator validator = new AtomicityValidator();
        String field = "chunk.allocated";
        validator.markInvocationStart();
        validator.recordOwnershipOffered(90, 7, 1);
        validator.recordOwnershipTaken(90, 7, 3);
        takeFirstThenLateWrite(validator, field, 6);
        assertTrue(validator.analyze().hasIssues(),
                "Thread 6 neither took generation 2 (thread 2) nor owned generation 1 (thread 3); "
                        + "its write under a lock thread 2 never held is an alias");
    }

    /**
     * A take out of container 7 by thread 2, its unlocked write, a write by {@code lateWriter}
     * under its own lock, then two more takes that close the generation.
     */
    private static void takeFirstThenLateWrite(AtomicityValidator validator, String field,
                                               long lateWriter) {
        validator.recordOwnershipTaken(90, 7, 2);
        agentAccess(validator, field, true, 2, NO_LOCKS, 90);
        agentAccess(validator, field, true, lateWriter, WRITE_LOCK, 90);
        validator.recordOwnershipTaken(90, 7, 4);
        agentAccess(validator, field, true, 4, NO_LOCKS, 90);
        validator.markInvocationStart();
        validator.recordOwnershipTaken(90, 7, 5);
        agentAccess(validator, field, true, 5, NO_LOCKS, 90);
    }

    @Test
    @DisplayName("atomicity: reset forgets which thread took each generation (#630)")
    void atomicityResetForgetsGenerationTakers() {
        AtomicityValidator validator = new AtomicityValidator();
        lateAccessByPreviousOwner(validator, 1);
        assertFalse(validator.analyze().hasIssues(), "Precondition: the first run is a clean hand-off");
        validator.reset();
        lateAccessByPreviousOwner(validator, 11);
        assertFalse(validator.analyze().hasIssues(),
                "The second run is the same clean hand-off on other threads. Takers remembered from "
                        + "before reset() name threads 1 and 2 as generation 1's owners, and thread "
                        + "11's late access then reads as an alias");
    }

    /** A build by {@code base}, a take by {@code base + 1}, a late access by the builder, two more takes. */
    private static void lateAccessByPreviousOwner(AtomicityValidator validator, long base) {
        String field = "chunk.allocated";
        validator.markInvocationStart();
        agentAccess(validator, field, true, base, WRITE_LOCK, 90);
        validator.recordOwnershipTaken(90, base + 1);
        agentAccess(validator, field, true, base + 1, NO_LOCKS, 90);
        agentAccess(validator, field, true, base, WRITE_LOCK, 90);
        validator.recordOwnershipTaken(90, base + 3);
        agentAccess(validator, field, true, base + 3, NO_LOCKS, 90);
        validator.markInvocationStart();
        validator.recordOwnershipTaken(90, base + 4);
        agentAccess(validator, field, true, base + 4, NO_LOCKS, 90);
    }

    /**
     * Three rounds of: a take by a new thread, that taker's unlocked read and write, and, when
     * {@code withAlias}, a write by thread 99 under its own lock after the taker's last access.
     */
    private static void takeThenMaybeAliasWriteLast(AtomicityValidator validator, int identity,
                                                    boolean withAlias) {
        String field = "chunk.allocated";
        validator.markInvocationStart();
        agentAccess(validator, field, true, 1, WRITE_LOCK, identity);
        long thread = 1;
        for (int round = 0; round < 3; round++) {
            validator.markInvocationStart();
            thread++;
            validator.recordOwnershipTaken(identity, thread);
            agentAccess(validator, field, false, thread, NO_LOCKS, identity);
            agentAccess(validator, field, true, thread, NO_LOCKS, identity);
            if (withAlias) {
                agentAccess(validator, field, true, 99, OTHER_LOCK, identity);
            }
        }
    }

    /**
     * Construction under one lock, a shared phase under a second, then a third lock after the
     * point where {@code withTake} records a take.
     */
    private static void migrateBetweenLocks(AtomicityValidator validator, int identity,
                                            boolean withTake) {
        String field = "chunk.allocated";
        validator.markInvocationStart();
        agentAccess(validator, field, true, 1, THIRD_LOCK, identity);
        for (long thread = 2; thread <= 3; thread++) {
            agentAccess(validator, field, false, thread, WRITE_LOCK, identity);
            agentAccess(validator, field, true, thread, WRITE_LOCK, identity);
        }
        validator.markInvocationStart();
        for (long thread = 2; thread <= 3; thread++) {
            agentAccess(validator, field, false, thread, WRITE_LOCK, identity);
            agentAccess(validator, field, true, thread, WRITE_LOCK, identity);
        }
        if (withTake) {
            validator.recordOwnershipTaken(identity, 4);
        }
        for (long thread = 4; thread <= 5; thread++) {
            agentAccess(validator, field, false, thread, OTHER_LOCK, identity);
            agentAccess(validator, field, true, thread, OTHER_LOCK, identity);
        }
        validator.markInvocationStart();
        for (long thread = 4; thread <= 5; thread++) {
            agentAccess(validator, field, false, thread, OTHER_LOCK, identity);
            agentAccess(validator, field, true, thread, OTHER_LOCK, identity);
        }
    }

    /** Several threads per round each take the receiver, when {@code withTake}, and use it unlocked. */
    private static void takeAndUseUnlocked(AtomicityValidator validator, int identity,
                                           boolean withTake) {
        String field = "chunk.allocated";
        long thread = 1;
        validator.markInvocationStart();
        agentAccess(validator, field, true, thread, WRITE_LOCK, identity);
        for (int round = 0; round < 3; round++) {
            if (round > 0) {
                validator.markInvocationStart();
            }
            for (int user = 0; user < 3; user++) {
                thread++;
                if (withTake) {
                    validator.recordOwnershipTaken(identity, thread);
                }
                agentAccess(validator, field, false, thread, NO_LOCKS, identity);
                agentAccess(validator, field, true, thread, NO_LOCKS, identity);
            }
        }
    }

    @Test
    @DisplayName("atomicity: the settled single-check cache is silent (#313)")
    void atomicitySettledSingleCheckCacheIsSilent() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        agentAccess(validator, "writer.serializerCache", false, 1, NO_LOCKS, 99);
        agentAccess(validator, "writer.serializerCache", false, 2, NO_LOCKS, 99);
        agentAccess(validator, "writer.serializerCache", true, 1, NO_LOCKS, 99);
        agentAccess(validator, "writer.serializerCache", true, 2, NO_LOCKS, 99);
        for (int round = 0; round < 2; round++) {
            validator.markInvocationStart();
            agentAccess(validator, "writer.serializerCache", false, 1, NO_LOCKS, 99);
            agentAccess(validator, "writer.serializerCache", false, 2, NO_LOCKS, 99);
        }
        assertFalse(validator.analyze().hasIssues(),
                "Both threads missed, both filled, and one write was lost - then the cache "
                        + "settled: two later rounds of reads from both threads and not another "
                        + "write. That convergence is jackson's racy single-check idiom doing "
                        + "what it is designed to do, and the lost update cost a recomputation");
    }

    @Test
    @DisplayName("atomicity: lost updates that keep writing every round still fire (#313)")
    void atomicityStillFiresWhenWritesNeverSettle() {
        AtomicityValidator validator = new AtomicityValidator();
        for (int round = 0; round < 3; round++) {
            validator.markInvocationStart();
            agentAccess(validator, "counter.value", false, 1, NO_LOCKS, 98);
            agentAccess(validator, "counter.value", false, 2, NO_LOCKS, 98);
            agentAccess(validator, "counter.value", true, 1, NO_LOCKS, 98);
            agentAccess(validator, "counter.value", true, 2, NO_LOCKS, 98);
        }
        assertTrue(validator.analyze().hasIssues(),
                "A read-modify-write that races in every round is a lost update, not a cache: "
                        + "nothing converges. The #313 rule keys on settling, so this must stay "
                        + "as loud as it ever was");
    }

    @Test
    @DisplayName("atomicity: writes spread over more rounds than writers are not warming (#313)")
    void atomicityStillFiresWhenWarmingOutlastsTheWriters() {
        AtomicityValidator validator = new AtomicityValidator();
        for (int round = 0; round < 3; round++) {
            validator.markInvocationStart();
            agentAccess(validator, "phase.counter", false, 1, NO_LOCKS, 95);
            agentAccess(validator, "phase.counter", false, 2, NO_LOCKS, 95);
            agentAccess(validator, "phase.counter", true, 1, NO_LOCKS, 95);
            agentAccess(validator, "phase.counter", true, 2, NO_LOCKS, 95);
        }
        for (int round = 0; round < 3; round++) {
            validator.markInvocationStart();
            agentAccess(validator, "phase.counter", false, 1, NO_LOCKS, 95);
            agentAccess(validator, "phase.counter", false, 2, NO_LOCKS, 95);
        }
        assertTrue(validator.analyze().hasIssues(),
                "Two writers cannot take three rounds to warm a single-check cache: each extra "
                        + "warm round exists because a loser re-missed, and there are only so "
                        + "many losers. A counter that stops being written mid-run must not "
                        + "out-settle its own warming");
    }

    @Test
    @DisplayName("atomicity: a one-shot view field settles by its receiver staying in service (#313)")
    void atomicityOneShotViewFieldSettlesByReceiverActivity() {
        AtomicityValidator validator = new AtomicityValidator();
        // Jackson's PrivateMaxEntriesMap.entrySet: two threads race the lazy view creation once,
        // the field is never touched again, and the map itself stays hot for the rest of the run.
        validator.markInvocationStart();
        agentAccess(validator, "map.entrySetView", false, 1, NO_LOCKS, 94);
        agentAccess(validator, "map.entrySetView", false, 2, NO_LOCKS, 94);
        agentAccess(validator, "map.entrySetView", true, 1, NO_LOCKS, 94);
        agentAccess(validator, "map.entrySetView", true, 2, NO_LOCKS, 94);
        for (int round = 0; round < 2; round++) {
            validator.markInvocationStart();
            agentAccess(validator, "map.size", false, 1, NO_LOCKS, 94);
            agentAccess(validator, "map.size", false, 2, NO_LOCKS, 94);
        }
        assertFalse(validator.analyze().hasIssues(),
                "Both threads missed the view check and both created it: a lost write costs one "
                        + "extra view object and nothing else. The field cannot show settled "
                        + "reads because nothing reads it again, but the run kept executing for "
                        + "two more rounds with the field never raced again, which is the same "
                        + "convergence the settled-cache rule accepts on the run's own clock");
    }

    @Test
    @DisplayName("atomicity: a one-shot object one thread writes twice does not settle on the run's clock (#1133)")
    void atomicityOneShotObjectWrittenTwiceByOneThreadStillFires() {
        AtomicityValidator validator = new AtomicityValidator();
        // The corpus hand-off row: thread 1 increments a fresh object and offers it, thread 2
        // takes it and increments it, and thread 1 increments it again. The object is never seen
        // after its round, exactly as a one-shot view field is not.
        validator.markInvocationStart();
        agentAccess(validator, "handed.touched", false, 1, NO_LOCKS, 93);
        agentAccess(validator, "handed.touched", true, 1, NO_LOCKS, 93);
        agentAccess(validator, "handed.touched", false, 2, NO_LOCKS, 93);
        agentAccess(validator, "handed.touched", false, 1, NO_LOCKS, 93);
        agentAccess(validator, "handed.touched", true, 2, NO_LOCKS, 93);
        agentAccess(validator, "handed.touched", true, 1, NO_LOCKS, 93);
        for (int round = 0; round < 2; round++) {
            validator.markInvocationStart();
        }
        assertTrue(validator.analyze().hasIssues(),
                "A lazily created value is stored at most once per thread: after its own store a "
                        + "thread reads its own value and never misses again. Thread 1 stored "
                        + "twice, so this is a lost update on an object nobody looked at again, and "
                        + "the run going on afterwards proves nothing about it");
    }

    @Test
    @DisplayName("atomicity: a blind store is initialization, not a single-check cache (#313)")
    void atomicityStillFiresWhenTheWarmRoundStoreWasBlind() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        agentAccess(validator, "config.instance", false, 1, NO_LOCKS, 97);
        agentAccess(validator, "config.instance", true, 2, NO_LOCKS, 97);
        agentAccess(validator, "config.instance", false, 1, NO_LOCKS, 97);
        for (int round = 0; round < 2; round++) {
            validator.markInvocationStart();
            agentAccess(validator, "config.instance", false, 1, NO_LOCKS, 97);
            agentAccess(validator, "config.instance", false, 2, NO_LOCKS, 97);
        }
        assertTrue(validator.analyze().hasIssues(),
                "The store did not depend on a miss check - the writer never read the field - so "
                        + "this is racy initialization, not the single-check idiom, however "
                        + "quietly it settles afterwards");
    }

    @Test
    @DisplayName("atomicity: a run too short to show convergence keeps its finding (#313)")
    void atomicityDoesNotSettleWithoutTwoQuietRounds() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        agentAccess(validator, "lazy.holder", false, 1, NO_LOCKS, 96);
        agentAccess(validator, "lazy.holder", false, 2, NO_LOCKS, 96);
        agentAccess(validator, "lazy.holder", true, 1, NO_LOCKS, 96);
        agentAccess(validator, "lazy.holder", true, 2, NO_LOCKS, 96);
        validator.markInvocationStart();
        agentAccess(validator, "lazy.holder", false, 1, NO_LOCKS, 96);
        agentAccess(validator, "lazy.holder", false, 2, NO_LOCKS, 96);
        assertTrue(validator.analyze().hasIssues(),
                "One quiet round is not convergence, it is a short run. Silence here must be "
                        + "earned by evidence the field settled, so the default stays a finding");
    }


    /**
     * A view cache stores a value that then goes quiet, and stays excused (#326).
     *
     * <p>The silent half of the pair. Two threads miss the check and both create a view; one
     * store is lost, costing one extra object. Neither published view is written again, which is
     * what an effectively immutable value looks like in the access stream, so the settle excuse
     * that #313 established still applies with the value evidence in hand.
     */
    @Test
    @DisplayName("atomicity: a settled cache whose stored value goes quiet stays silent (#326)")
    void atomicitySettledCacheWithQuiescentValueIsSilent() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        agentAccess(validator, "holder.view", false, 1, NO_LOCKS, 60);
        agentAccess(validator, "holder.view", false, 2, NO_LOCKS, 60);
        agentStore(validator, "holder.view", 1, 60, 601);
        agentStore(validator, "holder.view", 2, 60, 602);
        // Both views are built and never touched again; the holder keeps being read.
        for (int round = 0; round < 2; round++) {
            validator.markInvocationStart();
            agentAccess(validator, "holder.view", false, 1, NO_LOCKS, 60);
            agentAccess(validator, "holder.view", false, 2, NO_LOCKS, 60);
        }
        assertFalse(validator.analyze().hasIssues(),
                "The field converged and neither published view was ever written again, which is "
                        + "what an idempotent value looks like. The #313 excuse is still owed, "
                        + "and the value evidence #326 adds must not take it away");
    }

    /**
     * A double-submit converges on the field and keeps mutating its payload, and fires (#326).
     *
     * <p>The loud half, and the blind spot #326 named. The access stream on {@code holder.job} is
     * identical to the view cache above - same miss checks, same racing stores, same settled
     * reads afterwards - because convergence is a property of the field. What differs is what was
     * stored: the submitted job keeps writing its own state after publication, so it was a side
     * effect rather than a value, and the work was done twice.
     */
    @Test
    @DisplayName("atomicity: a settled cache whose stored value keeps mutating fires (#326)")
    void atomicityDoubleSubmitShapedLikeACacheStillFires() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        agentAccess(validator, "holder.job", false, 1, NO_LOCKS, 70);
        agentAccess(validator, "holder.job", false, 2, NO_LOCKS, 70);
        agentStore(validator, "holder.job", 1, 70, 701);
        agentStore(validator, "holder.job", 2, 70, 702);
        for (int round = 0; round < 2; round++) {
            validator.markInvocationStart();
            agentAccess(validator, "holder.job", false, 1, NO_LOCKS, 70);
            agentAccess(validator, "holder.job", false, 2, NO_LOCKS, 70);
            // The losing submission is still running: its own state moves after publication,
            // which no idempotent value's does.
            agentAccess(validator, "job.state", true, 1, NO_LOCKS, 701);
        }
        assertTrue(validator.analyze().hasIssues(),
                "The field settled exactly as a view cache does, so convergence alone excused a "
                        + "double-submit: two threads both missed and both submitted, and the "
                        + "extra job kept running. A published value that keeps being written is "
                        + "a side effect, not an idempotent value");
    }

    /**
     * With no value evidence the answer is the one #313 gave, not a stricter one.
     *
     * <p>A stored identity of 0 means the weaver could not reach the value - a primitive write,
     * an older agent, or a payload of a type the agent does not weave, which includes every JDK
     * class. Absence of evidence must not become a finding, or the corpus's twenty-two
     * documented-safe subjects would go loud again on nothing at all.
     */
    @Test
    @DisplayName("atomicity: no value evidence keeps the previous answer (#326)")
    void atomicityWithoutValueEvidenceKeepsTheSettledExcuse() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        agentAccess(validator, "holder.opaque", false, 1, NO_LOCKS, 80);
        agentAccess(validator, "holder.opaque", false, 2, NO_LOCKS, 80);
        agentAccess(validator, "holder.opaque", true, 1, NO_LOCKS, 80);
        agentAccess(validator, "holder.opaque", true, 2, NO_LOCKS, 80);
        for (int round = 0; round < 2; round++) {
            validator.markInvocationStart();
            agentAccess(validator, "holder.opaque", false, 1, NO_LOCKS, 80);
            agentAccess(validator, "holder.opaque", false, 2, NO_LOCKS, 80);
        }
        assertFalse(validator.analyze().hasIssues(),
                "Nothing is known about what was stored, and nothing known must not become a "
                        + "finding. The rule only narrows where there is evidence to narrow with");
    }

    /**
     * A static single-check cache whose value goes quiet stays silent (#337).
     *
     * <p>The silent half of the static pair. Same shape as the instance view cache above, one
     * scope up: {@code if (INSTANCE == null) INSTANCE = create()} at class level. A static
     * field's receiver identity is 0 by construction, because the declaring class stands in for
     * a receiver it does not have, so this also pins that the value rule reads the same on the
     * identity-0 group as on a per-instance one.
     *
     * <p>Until the weaver reached a {@code PUTSTATIC}'s value this row could not exist: every
     * static store reported a stored identity of 0, which the rule reads as no evidence, so both
     * halves of the pair took the identity-0 path and neither said anything about the value.
     */
    @Test
    @DisplayName("atomicity: a static single-check cache whose value goes quiet stays silent (#337)")
    void atomicityStaticSingleCheckCacheWithQuiescentValueIsSilent() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        agentAccess(validator, "Registry.INSTANCE", false, 1, NO_LOCKS, 0);
        agentAccess(validator, "Registry.INSTANCE", false, 2, NO_LOCKS, 0);
        agentStore(validator, "Registry.INSTANCE", 1, 0, 901);
        agentStore(validator, "Registry.INSTANCE", 2, 0, 902);
        for (int round = 0; round < 2; round++) {
            validator.markInvocationStart();
            agentAccess(validator, "Registry.INSTANCE", false, 1, NO_LOCKS, 0);
            agentAccess(validator, "Registry.INSTANCE", false, 2, NO_LOCKS, 0);
        }
        assertFalse(validator.analyze().hasIssues(),
                "The static field converged and neither published instance was written again, "
                        + "which is what an effectively immutable singleton looks like. The #313 "
                        + "settle excuse is owed here exactly as it is on an instance field, and "
                        + "the static value evidence #337 adds must not take it away");
    }

    /**
     * A static lazy-init whose published value keeps mutating fires (#337).
     *
     * <p>The loud half, and the reason #337 was worth closing. The access stream on
     * {@code Registry.INSTANCE} is identical to the quiescent cache above, because convergence is
     * a property of the field and not of the payload. What differs is that the losing instance
     * keeps writing its own state after publication, so the class-scope miss check submitted the
     * work twice. Before the {@code PUTSTATIC} carried its value, this row was excused.
     */
    @Test
    @DisplayName("atomicity: a static lazy-init whose value keeps mutating fires (#337)")
    void atomicityStaticLazyInitWithLiveValueStillFires() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        agentAccess(validator, "Registry.INSTANCE", false, 1, NO_LOCKS, 0);
        agentAccess(validator, "Registry.INSTANCE", false, 2, NO_LOCKS, 0);
        agentStore(validator, "Registry.INSTANCE", 1, 0, 911);
        agentStore(validator, "Registry.INSTANCE", 2, 0, 912);
        for (int round = 0; round < 2; round++) {
            validator.markInvocationStart();
            agentAccess(validator, "Registry.INSTANCE", false, 1, NO_LOCKS, 0);
            agentAccess(validator, "Registry.INSTANCE", false, 2, NO_LOCKS, 0);
            // The instance that lost the race is still working: its own state moves after the
            // round that published it, which no effectively immutable singleton's does.
            agentAccess(validator, "Registry.state", true, 1, NO_LOCKS, 911);
        }
        assertTrue(validator.analyze().hasIssues(),
                "The static field settled exactly as the quiescent singleton does, so convergence "
                        + "alone excused a double initialization at class scope: both threads "
                        + "missed the check, both created, and the extra instance kept running. A "
                        + "published value that keeps being written is a side effect, not a value");
    }

    // ---- ConcurrentMapComputeRecursionDetector ----

    /**
     * A real re-entry, driven through a real {@code ConcurrentHashMap} rather than recorded by
     * hand (#341).
     *
     * <p>The sibling unit test drives the detector by calling {@code recordComputeStart} twice
     * directly, which pins the rule but says nothing about whether the shape it describes can
     * happen. This does: the nested {@code merge} runs inside the outer one's remapping function,
     * so both recordings are raised from inside a mapping function that really executed.
     *
     * <p>{@code merge} on a key that is already present is the shape that gets there.
     * {@code computeIfAbsent} on an absent key does not: the bin holds a reservation node and
     * {@code ConcurrentHashMap} throws {@code IllegalStateException("Recursive update")} before
     * the inner function runs, which is the reason this pair uses {@code merge} and the reason
     * the detector never sees that other shape. Here the bin holds a real node whose monitor the
     * re-entry re-acquires, monitors are reentrant, and the nested update is quietly overwritten
     * by the outer return value.
     */
    @Test
    @DisplayName("compute recursion: a merge whose function re-enters the same key fires (#341)")
    void computeRecursionFiresOnAMergeThatReallyReEnters() {
        ConcurrentMapComputeRecursionDetector detector =
                new ConcurrentMapComputeRecursionDetector();
        ConcurrentMap<String, String> map = new ConcurrentHashMap<>();
        map.put("k", "seed");
        Thread self = Thread.currentThread();

        map.merge("k", "outer", (oldOuter, newOuter) -> {
            detector.recordComputeStart(map, "k", self, "cache");
            try {
                return map.merge("k", "inner", (oldInner, newInner) -> {
                    detector.recordComputeStart(map, "k", self, "cache");
                    try {
                        return "nested";
                    } finally {
                        detector.recordComputeEnd(map, "k", self);
                    }
                });
            } finally {
                detector.recordComputeEnd(map, "k", self);
            }
        });

        assertTrue(detector.analyze().hasIssues(),
                "The nested merge ran inside the outer one's remapping function, so the same map, "
                        + "key and thread were inside a compute at once. If this is silent the "
                        + "detector has stopped seeing the only re-entry shape that reaches a "
                        + "mapping function at all, and its exposure is zero however many "
                        + "hand-written recordings still pass");
    }

    /**
     * The twin: the same call, recorded the same way, with a function that stays out of the map.
     *
     * <p>Without this half, a detector that reported every {@code recordComputeStart} would pass
     * the row above. The recorded shape is identical except for the one thing the detector is
     * looking for, so what separates them is re-entry and nothing else.
     */
    @Test
    @DisplayName("compute recursion: a merge whose function stays out of the map is silent (#341)")
    void computeRecursionSilentWhenTheFunctionDoesNotReEnter() {
        ConcurrentMapComputeRecursionDetector detector =
                new ConcurrentMapComputeRecursionDetector();
        ConcurrentMap<String, String> map = new ConcurrentHashMap<>();
        map.put("k", "seed");
        Thread self = Thread.currentThread();

        map.merge("k", "outer", (oldValue, newValue) -> {
            detector.recordComputeStart(map, "k", self, "cache");
            try {
                return oldValue + '+';
            } finally {
                detector.recordComputeEnd(map, "k", self);
            }
        });

        assertFalse(detector.analyze().hasIssues(),
                "One start, one end, no re-entry. A merge whose remapping function does not touch "
                        + "the map is the correct use of it, and reporting it would make the "
                        + "detector fire on every instrumented compute*");
    }

    /**
     * A nested compute on a <em>different</em> key of the same map, which used to be excused
     * (#343).
     *
     * <p>The shape example 40 ships to demonstrate this detector, and the one the detector could
     * not see: its evidence used to be keyed on map, key and thread together, so a mapping
     * function that reached the same map under another key was invisible. The contract it breaks
     * is not key-scoped. {@code ConcurrentHashMap.computeIfAbsent} says "the mapping function
     * must not modify this map", full stop.
     *
     * <p>Driven with {@code merge} over two seeded keys because that is deterministic. The
     * {@code computeIfAbsent} version of the same shape depends on whether the two keys land in
     * the same bin: measured over 200 fresh maps it ran and returned 198 times and threw twice,
     * which is a fine thing to report and a poor thing to assert on.
     */
    @Test
    @DisplayName("compute recursion: a nested compute on another key of the same map fires (#343)")
    void computeRecursionFiresWhenTheFunctionReachesAnotherKeyOfTheSameMap() {
        ConcurrentMapComputeRecursionDetector detector =
                new ConcurrentMapComputeRecursionDetector();
        ConcurrentMap<String, String> map = new ConcurrentHashMap<>();
        map.put("outer", "seed");
        map.put("inner", "seed");
        Thread self = Thread.currentThread();

        map.merge("outer", "v", (oldOuter, newOuter) -> {
            detector.recordComputeStart(map, "outer", self, "cache");
            try {
                return map.merge("inner", "v", (oldInner, newInner) -> {
                    detector.recordComputeStart(map, "inner", self, "cache");
                    try {
                        return "nested";
                    } finally {
                        detector.recordComputeEnd(map, "inner", self);
                    }
                });
            } finally {
                detector.recordComputeEnd(map, "outer", self);
            }
        });

        assertTrue(detector.analyze().hasIssues(),
                "The remapping function for 'outer' modified the same map under 'inner' while it "
                        + "was still running. That is the documented prohibition, and it is the "
                        + "shape most likely to be in code that ships because it usually returns "
                        + "normally. Silence here is the excuse #343 removed, coming back");
    }

    /**
     * The boundary that keeps the rule above from firing on ordinary code.
     *
     * <p>The same nesting, one map apart. A mapping function that consults or fills some
     * <em>other</em> structure is not what the contract forbids, and it is common: a cache whose
     * loader reads a second cache would report on every call if the rule keyed on the thread
     * alone. This is the half that makes the cross-key rule safe to turn on by default.
     */
    @Test
    @DisplayName("compute recursion: nesting into a different map is not reported (#343)")
    void computeRecursionSilentWhenTheNestedComputeIsOnAnotherMap() {
        ConcurrentMapComputeRecursionDetector detector =
                new ConcurrentMapComputeRecursionDetector();
        ConcurrentMap<String, String> outerMap = new ConcurrentHashMap<>();
        ConcurrentMap<String, String> innerMap = new ConcurrentHashMap<>();
        outerMap.put("k", "seed");
        innerMap.put("k", "seed");
        Thread self = Thread.currentThread();

        outerMap.merge("k", "v", (oldOuter, newOuter) -> {
            detector.recordComputeStart(outerMap, "k", self, "outer-cache");
            try {
                return innerMap.merge("k", "v", (oldInner, newInner) -> {
                    detector.recordComputeStart(innerMap, "k", self, "inner-cache");
                    try {
                        return "nested";
                    } finally {
                        detector.recordComputeEnd(innerMap, "k", self);
                    }
                });
            } finally {
                detector.recordComputeEnd(outerMap, "k", self);
            }
        });

        assertFalse(detector.analyze().hasIssues(),
                "Two maps, so neither mapping function modified the map it was computing for. "
                        + "ConcurrentHashMap's prohibition is per map; a detector that reported "
                        + "this would fire on every layered cache in the world");
    }

    // ---- SharedMessageDigestDetector ----

    @Test
    @DisplayName("digest: unsynchronized shared MessageDigest fires (true positive)")
    void digestDetectorFiresOnUnsynchronizedSharing() throws InterruptedException {
        SharedMessageDigestDetector detector = new SharedMessageDigestDetector();
        MessageDigest digest = sha256();
        Runnable update = () -> {
            digest.update((byte) 1);
            detector.recordAccess(digest, "shared-digest", Thread.currentThread());
        };
        onTwoThreads(update, update);

        assertTrue(detector.analyze().hasIssues(),
                "MessageDigest is genuinely not thread-safe; unsynchronized concurrent "
                        + "update() interleaves hash state");
    }

    @Test
    @DisplayName("digest: the synchronized(digest) twin stays silent (true negative since guard-on-self)")
    void digestDetectorStaysSilentOnTheSynchronizedSelfTwin() throws InterruptedException {
        SharedMessageDigestDetector detector = new SharedMessageDigestDetector();
        MessageDigest digest = sha256();
        Runnable update = () -> {
            synchronized (digest) {
                digest.update((byte) 1);
                detector.recordAccess(digest, "shared-digest", Thread.currentThread());
            }
        };
        onTwoThreads(update, update);

        assertFalse(detector.analyze().hasIssues(),
                "TRUE NEGATIVE since guard-on-self awareness: every access held the "
                        + "digest's own monitor, which is exactly the synchronized(digest) "
                        + "idiom, so the sharing is recognized as guarded. Firing here "
                        + "means the holdsLock probe regressed");
    }

    @Test
    @DisplayName("digest: an external-lock twin still fires (pinned false positive)")
    void digestDetectorStillFiresWhenGuardedByAnExternalLock() throws InterruptedException {
        SharedMessageDigestDetector detector = new SharedMessageDigestDetector();
        MessageDigest digest = sha256();
        Object lock = new Object();
        Runnable update = () -> {
            synchronized (lock) {
                digest.update((byte) 1);
                detector.recordAccess(digest, "shared-digest", Thread.currentThread());
            }
        };
        onTwoThreads(update, update);

        assertTrue(detector.analyze().hasIssues(),
                "PINNED FALSE POSITIVE: the guard is a separate lock object, which the "
                        + "holdsLock probe on the instance cannot see. If this went silent "
                        + "the detector gained general lock awareness - flip this assertion "
                        + "and update detector-accuracy-eval.md");
    }

    @Test
    @DisplayName("digest: a declared external lock is recognised (the FP above, closed)")
    void digestDetectorIsSilentWhenOneDeclaredLockGuardsEveryAccess() throws InterruptedException {
        SharedMessageDigestDetector detector = new SharedMessageDigestDetector();
        MessageDigest digest = sha256();
        ReentrantLock lock = new ReentrantLock();
        Runnable update = () -> {
            try (var held = AsyncTestContext.holdingLock(lock)) {
                lock.lock();
                try {
                    digest.update((byte) 1);
                    detector.recordAccess(digest, "shared-digest", Thread.currentThread());
                } finally {
                    lock.unlock();
                }
            }
        };
        onTwoThreads(update, update);

        assertFalse(detector.analyze().hasIssues(),
                "Same shared MessageDigest and the same two threads as the pinned false positive "
                        + "above; the only difference is that this lock is declared, so "
                        + "SelfGuard.TrackedInstance intersects it in and one lock covers every "
                        + "access. This capability already existed - HeldLocks.intersect has "
                        + "handled declared locks since the guard-on-self probe grew into a "
                        + "lockset - but nothing pinned it, so it could have been lost in a "
                        + "refactor without a single test going red. That is what this is for.");
    }

    // ---- SharedStatefulCryptoDetector ----

    @Test
    @DisplayName("stateful crypto: unsynchronized shared Mac fires (true positive)")
    void statefulCryptoFiresOnUnsynchronizedSharing() throws Exception {
        SharedStatefulCryptoDetector detector = new SharedStatefulCryptoDetector();
        Mac mac = Mac.getInstance("HmacSHA256");
        Runnable use = () -> detector.recordAccess(mac, "shared-mac", Thread.currentThread());
        onTwoThreads(use, use);

        assertTrue(detector.analyze().hasIssues(),
                "Mac folds bytes from both callers into one running digest; "
                        + "unsynchronized sharing breaks integrity silently");
    }

    @Test
    @DisplayName("stateful crypto: the synchronized(mac) twin stays silent (true negative since guard-on-self)")
    void statefulCryptoStaysSilentOnTheSynchronizedSelfTwin() throws Exception {
        SharedStatefulCryptoDetector detector = new SharedStatefulCryptoDetector();
        Mac mac = Mac.getInstance("HmacSHA256");
        Runnable use = () -> {
            synchronized (mac) {
                detector.recordAccess(mac, "shared-mac", Thread.currentThread());
            }
        };
        onTwoThreads(use, use);

        assertFalse(detector.analyze().hasIssues(),
                "Every access held the Mac's own monitor, so the init/update/doFinal "
                        + "sequences are mutually excluded; the guard-on-self idiom must "
                        + "not be flagged");
    }

    // ---- SharedSecureRandomDetector ----

    @Test
    @DisplayName("secure random: the documented-safe shared idiom reports, as a MEDIUM contention note")
    void secureRandomSharedIdiomReportsAtMedium() throws InterruptedException {
        SharedSecureRandomDetector detector = new SharedSecureRandomDetector();
        SecureRandom rng = new SecureRandom();
        Runnable draw = () -> {
            rng.nextInt();
            detector.recordAccess(rng, "shared-rng", Thread.currentThread());
        };
        onTwoThreads(draw, draw);

        SharedSecureRandomDetector.Report report = detector.analyze();
        assertTrue(report.hasIssues(),
                "The detector still reports the sharing - as an observation");
        assertEquals(IssueSeverity.MEDIUM, IssueSeverity.fromReport(report.toString()),
                "java.security.SecureRandom documents instances as safe for concurrent "
                        + "use; on JDK providers this finding is a contention note, and "
                        + "gating it above MEDIUM would fail builds over correct code");
    }

    // ---- LockOrderValidator ----

    @Test
    @DisplayName("lock order: an A->B / B->A inversion fires without needing a deadlock (true positive)")
    void lockOrderValidatorFiresOnInversion() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object a = new Object();
        Object b = new Object();
        // Two threads, one order each: one thread taking both orders cannot deadlock with itself
        // and is not reported (#1242). Nothing is really locked, so nothing can deadlock here.
        onTwoThreads(() -> acquireInOrder(validator, a, b), () -> acquireInOrder(validator, b, a));

        assertTrue(validator.validateLockOrder().hasIssues(),
                "Both nesting directions were recorded; the cycle exists whether or not "
                        + "the schedule ever made it deadlock. Firing here, before the "
                        + "deadlock happens, is this validator's whole value");
    }

    @Test
    @DisplayName("lock order: consistent A->B ordering stays silent (true negative)")
    void lockOrderValidatorStaysSilentOnConsistentOrdering() throws InterruptedException {
        LockOrderValidator validator = new LockOrderValidator();
        Object a = new Object();
        Object b = new Object();
        onTwoThreads(() -> acquireInOrder(validator, a, b), () -> acquireInOrder(validator, a, b));

        assertFalse(validator.validateLockOrder().hasIssues(),
                "Consistent ordering is the fix for lock-order deadlocks; a validator "
                        + "that flags it would make the fix look as broken as the bug");
    }

    private static void acquireInOrder(LockOrderValidator validator, Object first, Object second) {
        validator.recordLockAcquisition(first);
        validator.recordLockAcquisition(second);
        validator.recordLockRelease(second);
        validator.recordLockRelease(first);
    }

    // ---- AtomicNonAtomicUpdateDetector ----

    @Test
    @DisplayName("atomic misuse: get-then-set fires (true positive)")
    void nonAtomicUpdateDetectorFiresOnGetThenSet() throws InterruptedException {
        AtomicNonAtomicUpdateDetector detector = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        Runnable getThenSet = () -> {
            int current = counter.get();
            detector.recordGet(counter, "counter", Thread.currentThread());
            counter.set(current + 1);
            detector.recordSet(counter, "counter", Thread.currentThread());
        };
        onTwoThreads(getThenSet, getThenSet);

        assertTrue(detector.analyze().hasIssues(),
                "get() then set() on an atomic is a lost update between the two calls; "
                        + "the atomic type does not make the compound atomic");
    }

    @Test
    @DisplayName("atomic misuse: the CAS twin stays silent (true negative)")
    void nonAtomicUpdateDetectorStaysSilentOnCas() throws InterruptedException {
        AtomicNonAtomicUpdateDetector detector = new AtomicNonAtomicUpdateDetector();
        AtomicInteger counter = new AtomicInteger();
        Runnable casLoop = () -> {
            int current;
            do {
                current = counter.get();
                detector.recordGet(counter, "counter", Thread.currentThread());
            } while (!counter.compareAndSet(current, current + 1));
            detector.recordCas(counter, "counter", Thread.currentThread());
        };
        onTwoThreads(casLoop, casLoop);

        assertFalse(detector.analyze().hasIssues(),
                "compareAndSet closes the get-to-write window; the per-thread state "
                        + "machine clears the pending get on recordCas, so the correct "
                        + "idiom is distinguishable from the broken one - this detector "
                        + "genuinely has both directions");
    }

    // ---- DeadlockDetector ----

    @Test
    @DisplayName("deadlock: ordered locking stays silent (true negative; the true-positive lives in DetectionCoverageTest)")
    void deadlockDetectorStaysSilentOnOrderedLocking() throws InterruptedException {
        DeadlockDetector detector = new DeadlockDetector();
        Object a = new Object();
        Object b = new Object();
        Runnable ordered = () -> {
            synchronized (a) {
                synchronized (b) {
                    // consistent A->B nesting: deadlock-free by construction
                }
            }
        };
        onTwoThreads(ordered, ordered);

        assertFalse(detector.analyze().hasIssues(),
                "ThreadMXBean.findDeadlockedThreads() confirms a live circular wait or "
                        + "nothing; correct code cannot trip it. The firing direction - a "
                        + "real deadlock, no instrumentation - is pinned by "
                        + "DetectionCoverageTest.deadlockIsReportedWithoutAnyInstrumentation");
    }

    // ---- FalseSharingDetector ----

    @Test
    @DisplayName("false sharing: silent by default, on the buggy shape and its twin alike")
    void falseSharingStaysSilentWhileTheExperimentalGateIsOff() throws InterruptedException {
        assertFalse(Boolean.getBoolean(FalseSharingDetector.EXPERIMENTAL_PROPERTY),
                "This pins the default, so it has to run with the property unset. Something "
                        + "earlier in this JVM set it and did not restore it.");

        FalseSharingDetector detector = new FalseSharingDetector();
        AdjacentFields shared = new AdjacentFields();
        onTwoThreads(
                () -> detector.recordFieldAccess(shared, "first", long.class),
                () -> {
                    detector.recordFieldAccess(shared, "first", long.class);
                    detector.recordFieldAccess(shared, "second", long.class);
                });

        assertFalse(detector.analyze().hasIssues(),
                "Two threads touched two fields eight bytes apart, which is the shape this "
                        + "detector looks for, and it must still report nothing: the offsets it "
                        + "computes are declaration-order arithmetic that real JVM layout "
                        + "(reordering, compressed oops, @Contended padding) does not follow, and "
                        + "keying is per class rather than per object. Findings are therefore "
                        + "opt-in. If this goes red, the experimental gate has been weakened and "
                        + "every consumer now gets pairs the detector cannot substantiate");
    }

    @Test
    @DisplayName("false sharing: the opt-in property is what produces findings, and nothing else")
    void falseSharingReportsOnlyWhenExplicitlyOptedIn() throws InterruptedException {
        FalseSharingDetector detector = new FalseSharingDetector();
        AdjacentFields shared = new AdjacentFields();
        onTwoThreads(
                () -> detector.recordFieldAccess(shared, "first", long.class),
                () -> {
                    detector.recordFieldAccess(shared, "first", long.class);
                    detector.recordFieldAccess(shared, "second", long.class);
                });

        // Recording is unaffected by the property, so opting in and re-analyzing the same
        // instance is enough - this needs no second run, which is what makes the pair testable
        // in one JVM at all.
        String previous = System.getProperty(FalseSharingDetector.EXPERIMENTAL_PROPERTY);
        try {
            System.setProperty(FalseSharingDetector.EXPERIMENTAL_PROPERTY, "true");
            assertTrue(detector.analyze().hasIssues(),
                    "With the property set, the same recorded accesses must produce the pair. A "
                            + "gate that suppresses findings permanently would make the detector "
                            + "dead code rather than experimental, and the catalog's claim that "
                            + "it is opt-in would be false in the other direction");

            assertEquals(IssueSeverity.LOW, IssueSeverity.fromReport(detector.analyze().toString()),
                    "The failOn gate reads a finding's severity out of this text, and defaults to "
                            + "HIGH when it finds no marker, so before #291 an advisory about "
                            + "cache-line adjacency reached the gate ranked as though it proved "
                            + "data corruption. This detector is experimental and its findings are "
                            + "documented as uncorrelated with the phenomenon, so LOW is the only "
                            + "ranking it can carry");
        } finally {
            if (previous == null) {
                System.clearProperty(FalseSharingDetector.EXPERIMENTAL_PROPERTY);
            } else {
                System.setProperty(FalseSharingDetector.EXPERIMENTAL_PROPERTY, previous);
            }
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static class Counter {
        int value;
    }

    /**
     * Two adjacent long fields: 8 bytes apart by the detector's declaration-order arithmetic,
     * so well inside the 64-byte cache line it looks for.
     */
    static class AdjacentFields {
        long first;
        long second;
    }

    // ---- ESSENTIALS preset: the detectors docs recommend for everyday CI ----

    @Test
    @DisplayName("lock leak: acquiring without releasing fires (true positive)")
    void lockLeakDetectorFiresOnAnUnreleasedLock() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        detector.registerLock(lock, "lock");
        Runnable leak = () -> detector.recordLockAcquired(lock, "lock");
        onTwoThreads(leak, leak);

        assertTrue(detector.analyze().hasIssues(),
                "two acquisitions and no release is the leak this detector exists for");
    }

    @Test
    @DisplayName("lock leak: the balanced twin stays silent (true negative)")
    void lockLeakDetectorStaysSilentWhenEveryAcquireIsReleased() throws InterruptedException {
        LockLeakDetector detector = new LockLeakDetector();
        ReentrantLock lock = new ReentrantLock();
        detector.registerLock(lock, "lock");
        Runnable balanced = () -> {
            lock.lock();
            detector.recordLockAcquired(lock, "lock");
            try {
                Thread.yield();
            } finally {
                detector.recordLockReleased(lock, "lock");
                lock.unlock();
            }
        };
        // A real lock here, unlike the leak case above: the balanced twin releases it, so the
        // second thread is never blocked. The leaking twin only records, because a ReentrantLock
        // genuinely left held would hang this test rather than fail it.
        onTwoThreads(balanced, balanced);

        assertFalse(detector.analyze().hasIssues(),
                "acquire and release counts match and no lock is held at analysis time, so this "
                        + "detector distinguishes the correct idiom from the broken one rather than "
                        + "counting how many threads touched the lock");
    }

    /**
     * One thread takes the lock and holds it until the other has timed out and backed off, so the
     * handled timeout happens on every run. {@code leak} decides whether the holder also re-enters
     * the lock without releasing the extra hold, the CounterService shape (#589).
     */
    private static Runnable holdUntilTheOtherTimesOut(ReentrantLockDetector detector,
            ReentrantLock lock, CountDownLatch otherTimedOut, boolean leak) {
        return () -> {
            try {
                if (lock.tryLock(20, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    detector.recordLockAcquired(lock, Thread.currentThread().getName());
                    try {
                        if (leak) {
                            lock.lock(); // a helper re-enters and never unlocks
                        }
                        otherTimedOut.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    } finally {
                        detector.recordLockReleased(lock, Thread.currentThread().getName());
                        lock.unlock();
                    }
                } else {
                    detector.recordLockTimeout(lock); // handled: back off
                    otherTimedOut.countDown();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
    }

    @Test
    @DisplayName("reentrant lock: a hold re-entered and never released fires (true positive)")
    void reentrantLockDetectorFiresOnAHoldLeftTaken() throws InterruptedException {
        ReentrantLockDetector detector = new ReentrantLockDetector();
        ReentrantLock lock = new ReentrantLock();
        detector.registerLock(lock, "counter-lock");
        CountDownLatch timedOut = new CountDownLatch(1);
        Runnable body = holdUntilTheOtherTimesOut(detector, lock, timedOut, true);
        onTwoThreads(body, body);

        assertTrue(detector.analyze().hasIssues(),
                "both threads are gone and the lock is still taken: the recorded pair balanced, "
                        + "but the lock itself says a hold was never given back. Report:\n"
                        + detector.analyze());
    }

    @Test
    @DisplayName("reentrant lock: the twin whose tryLock times out and backs off stays silent (true negative)")
    void reentrantLockDetectorStaysSilentOnAHandledTimeout() throws InterruptedException {
        ReentrantLockDetector detector = new ReentrantLockDetector();
        ReentrantLock lock = new ReentrantLock();
        detector.registerLock(lock, "counter-lock");
        CountDownLatch timedOut = new CountDownLatch(1);
        Runnable body = holdUntilTheOtherTimesOut(detector, lock, timedOut, false);
        onTwoThreads(body, body);

        assertEquals(0, timedOut.getCount(), "the premise: one tryLock really timed out");
        assertFalse(detector.analyze().hasIssues(),
                "the same contention and the same recorded timeout, handled by backing off, and the "
                        + "lock free at analysis. Until #589 the timeout alone was a HIGH finding. "
                        + "Report:\n" + detector.analyze());
    }

    @Test
    @DisplayName("reentrant lock: the same hold, taken by a thread still working at analysis, stays silent (true negative)")
    void reentrantLockDetectorStaysSilentOnAHoldItsHolderStillWorksUnder() throws InterruptedException {
        ReentrantLockDetector detector = new ReentrantLockDetector();
        ReentrantLock lock = new ReentrantLock();
        detector.registerLock(lock, "counter-lock");
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            lock.lock();
            detector.recordLockAcquired(lock, "holder");
            try {
                held.countDown();
                release.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                detector.recordLockReleased(lock, "holder");
                lock.unlock();
            }
        }, "still-working-holder");
        holder.start();
        try {
            assertTrue(held.await(10, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(lock.isLocked(), "the premise: the lock is taken at analysis");
            assertFalse(detector.analyze().hasIssues(),
                    "the lock is taken, but by a thread that is alive and not back in a pool, so it "
                            + "may still give it back. Until #609 this was reported as a leak. "
                            + "Report:\n" + detector.analyze());
        } finally {
            release.countDown();
            holder.join(10_000);
        }
    }

    @Test
    @DisplayName("completable future: completing exceptionally with no handler fires (true positive)")
    void completableFutureExceptionDetectorFiresOnAnUnhandledFailure() throws InterruptedException {
        CompletableFutureExceptionDetector detector = new CompletableFutureExceptionDetector();
        CompletableFuture<String> future = new CompletableFuture<>();
        detector.recordFutureCreated(future, "future");
        Runnable failIt = () -> {
            future.completeExceptionally(new IllegalStateException("boom"));
            detector.recordFutureCompleted(future, "future", false);
        };
        onTwoThreads(failIt, failIt);

        assertTrue(detector.analyze().hasIssues(),
                "a future that completed exceptionally with no handler registered loses the failure");
    }

    @Test
    @DisplayName("completable future: the handled twin stays silent (true negative)")
    void completableFutureExceptionDetectorStaysSilentWhenTheFailureIsHandled()
            throws InterruptedException {
        CompletableFutureExceptionDetector detector = new CompletableFutureExceptionDetector();
        CompletableFuture<String> future = new CompletableFuture<>();
        detector.recordFutureCreated(future, "future");
        Runnable handleIt = () -> {
            IllegalStateException failure = new IllegalStateException("boom");
            detector.recordExceptionHandled(future, "future", failure);
            future.completeExceptionally(failure);
            detector.recordFutureCompleted(future, "future", false);
        };
        onTwoThreads(handleIt, handleIt);

        assertFalse(detector.analyze().hasIssues(),
                "the same failure, with a handler registered, is handled code; a detector that still "
                        + "fired here would be reporting the exception rather than the missing handler");
    }

    @Test
    @DisplayName("concurrent modification: modifying during iteration fires (true positive)")
    void concurrentModificationDetectorFiresOnModificationDuringIteration()
            throws InterruptedException {
        ConcurrentModificationDetector detector = new ConcurrentModificationDetector();
        List<String> list = new ArrayList<>();
        detector.registerCollection(list, "list");
        Runnable modifyWhileIterating = () -> {
            detector.recordIterationStarted(list, "list");
            detector.recordModification(list, "list", "add");
            detector.recordIterationEnded(list, "list");
        };
        onTwoThreads(modifyWhileIterating, modifyWhileIterating);

        assertTrue(detector.analyze().hasIssues(),
                "a structural modification while an iterator is live is the bug this detector names");
    }

    @Test
    @DisplayName("concurrent modification: read-only concurrent iteration stays silent (true negative)")
    void concurrentModificationDetectorStaysSilentOnReadOnlyConcurrentIteration()
            throws InterruptedException {
        ConcurrentModificationDetector detector = new ConcurrentModificationDetector();
        List<String> list = new ArrayList<>();
        list.add("value");
        detector.registerCollection(list, "list");
        Runnable iterateOnly = () -> {
            detector.recordIterationStarted(list, "list");
            for (String ignored : list) {
                // read, never write
            }
            detector.recordIterationEnded(list, "list");
        };
        onTwoThreads(iterateOnly, iterateOnly);

        assertFalse(detector.analyze().hasIssues(),
                "two threads iterating an ArrayList nobody mutates is correct code: they observe "
                        + "the same stable list and no iterator can tear. Until #494 analyze() "
                        + "reported any collection iterated by more than one thread, with no "
                        + "modification required and no lock consulted, at VERDICT tier - whose "
                        + "contract is that a finding means the code is wrong");
    }

    @Test
    @DisplayName("concurrent modification: a thread-safe collection stays silent (true negative)")
    void concurrentModificationDetectorStaysSilentOnAThreadSafeCollection() throws InterruptedException {
        ConcurrentModificationDetector detector = new ConcurrentModificationDetector();
        List<String> list = new CopyOnWriteArrayList<>();
        detector.registerCollection(list, "list");
        Runnable safeModify = () -> {
            list.add("value");
            detector.recordModification(list, "list", "add");
        };
        onTwoThreads(safeModify, safeModify);

        assertFalse(detector.analyze().hasIssues(),
                "two threads adding to a CopyOnWriteArrayList is the type being used as designed. "
                        + "Until #292 the detector reported it, because analyze() flagged any "
                        + "collection touched by more than one thread whether or not the collection "
                        + "was thread-safe and whether or not an iterator was ever live, which is a "
                        + "false positive on the ESSENTIALS preset");
    }

    @Test
    @DisplayName("concurrent modification: a snapshot iterator makes modification-during-iteration safe")
    void concurrentModificationDetectorStaysSilentWhenTheIteratorIsASnapshot()
            throws InterruptedException {
        ConcurrentModificationDetector detector = new ConcurrentModificationDetector();
        List<String> list = new CopyOnWriteArrayList<>();
        detector.registerCollection(list, "list");
        Runnable modifyWhileIterating = () -> {
            detector.recordIterationStarted(list, "list");
            detector.recordModification(list, "list", "add");
            detector.recordIterationEnded(list, "list");
        };
        onTwoThreads(modifyWhileIterating, modifyWhileIterating);

        assertFalse(detector.analyze().hasIssues(),
                "modifying a CopyOnWriteArrayList while iterating it cannot throw: the iterator is a "
                        + "snapshot. The inferred finding is suppressed for types that cannot break");
    }

    @Test
    @DisplayName("concurrent modification: an explicitly observed CME is reported whatever the type")
    void concurrentModificationDetectorReportsAnObservedCmeEvenOnAThreadSafeCollection()
            throws InterruptedException {
        ConcurrentModificationDetector detector = new ConcurrentModificationDetector();
        List<String> list = new CopyOnWriteArrayList<>();
        detector.registerCollection(list, "list");
        Runnable observed = () -> detector.recordModificationDuringIteration(list, "list", "add");
        onTwoThreads(observed, observed);

        assertTrue(detector.analyze().hasIssues(),
                "recordModificationDuringIteration is the caller saying it saw one, not this "
                        + "detector inferring it. Suppressing an observation because the type looks "
                        + "safe would be the library overruling the evidence");
    }

    @Test
    @DisplayName("concurrent modification: an externally locked ArrayList still fires (pinned false positive)")
    void concurrentModificationDetectorStillFiresOnAnExternallyLockedArrayList()
            throws InterruptedException {
        ConcurrentModificationDetector detector = new ConcurrentModificationDetector();
        List<String> list = new ArrayList<>();
        Object guard = new Object();
        detector.registerCollection(list, "list");
        Runnable guardedModify = () -> {
            synchronized (guard) {
                list.add("value");
                detector.recordModification(list, "list", "add");
            }
        };
        onTwoThreads(guardedModify, guardedModify);

        assertTrue(detector.analyze().hasIssues(),
                "This is the limit that keeps CONCURRENT_MODIFICATIONS at PROMPT rather than "
                        + "VERDICT. An ArrayList guarded by a lock the detector was never told about "
                        + "is correct code, and the mutation-count finding still stands, exactly as "
                        + "it does for the other detectors with no lock model. Fixing #292 removed "
                        + "the findings the collection's own type ruled out, not the ones an "
                        + "invisible lock rules out");
    }

    /**
     * A genuinely thread-safe collection that does not live in {@code java.util.concurrent}.
     *
     * <p>Local rather than a real library class on purpose: the point is the model, not guava. The
     * detector decides safety from the class's package name, so any correct third-party collection
     * lands on the wrong side of it, and a local class shows that without a dependency.
     */
    private static final class ThreadSafeBag extends java.util.AbstractCollection<String> {
        private final List<String> backing = java.util.Collections.synchronizedList(new ArrayList<>());

        @Override
        public boolean add(String value) {
            return backing.add(value);
        }

        @Override
        public java.util.Iterator<String> iterator() {
            return backing.iterator();
        }

        @Override
        public int size() {
            return backing.size();
        }
    }

    /** The same bag, named the way the ecosystem names thread-safe collections. */
    private static final class ConcurrentBag extends java.util.AbstractCollection<String> {
        private final List<String> backing = java.util.Collections.synchronizedList(new ArrayList<>());

        @Override
        public boolean add(String value) {
            return backing.add(value);
        }

        @Override
        public java.util.Iterator<String> iterator() {
            return backing.iterator();
        }

        @Override
        public int size() {
            return backing.size();
        }
    }

    @Test
    @DisplayName("concurrent modification: a collection named by the concurrent convention stays silent (#395)")
    void concurrentModificationDetectorIsSilentOnACollectionNamedConcurrent()
            throws InterruptedException {
        ConcurrentModificationDetector detector = new ConcurrentModificationDetector();
        ConcurrentBag bag = new ConcurrentBag();
        detector.registerCollection(bag, "bag");
        Runnable mutate = () -> {
            bag.add("value");
            detector.recordModification(bag, "bag", "add");
        };
        onTwoThreads(mutate, mutate);

        assertFalse(detector.analyze().hasIssues(),
                "Byte for byte the same collection as the pinned row below, renamed. That is the "
                        + "whole of #395: only the JDK puts concurrent collections in "
                        + "java.util.concurrent, so a package test reads every correct "
                        + "third-party one as unsafe. The name is the only signal Java offers, "
                        + "and the ecosystem uses it consistently - measured against guava's "
                        + "ConcurrentHashMultiset and commons-collections4's "
                        + "SynchronizedCollection, both of which were reported before this and "
                        + "are silent after, with commons' documented-unsafe maps still firing.");
    }

    @Test
    @DisplayName("concurrent modification: a thread-safe collection outside java.util.concurrent still fires (pinned false positive)")
    void concurrentModificationDetectorFiresOnAThreadSafeCollectionItCannotRecognise()
            throws InterruptedException {
        ConcurrentModificationDetector detector = new ConcurrentModificationDetector();
        ThreadSafeBag bag = new ThreadSafeBag();
        detector.registerCollection(bag, "bag");
        Runnable mutate = () -> {
            bag.add("value");
            detector.recordModification(bag, "bag", "add");
        };
        onTwoThreads(mutate, mutate);

        assertTrue(detector.analyze().hasIssues(),
                "PINNED FALSE POSITIVE, and what is left of it after #395. The detector now "
                        + "recognises the naming convention the ecosystem actually uses - "
                        + "Concurrent*, CopyOnWrite*, Synchronized* - so guava's "
                        + "ConcurrentHashMultiset and commons-collections4's "
                        + "SynchronizedCollection are silent where they used to report. This bag "
                        + "is thread-safe and says so nowhere in its name, which is the residue: "
                        + "a name is the only signal Java offers, so a collection that keeps its "
                        + "safety to itself is still reported. "
                        + "A denylist would have closed this too, at the cost of going silent "
                        + "on commons-collections4's documented-unsafe maps, which is a worse "
                        + "trade for a detector whose job is finding them. If this ever goes "
                        + "silent, the model gained real evidence of thread-safety - flip the "
                        + "assertion and update detector-accuracy-eval.md.");
    }

    @Test
    @DisplayName("concurrent modification: a declared external lock is recognised (the FP above, closed)")
    void concurrentModificationDetectorIsSilentWhenOneDeclaredLockGuardsEveryMutation()
            throws InterruptedException {
        ConcurrentModificationDetector detector = new ConcurrentModificationDetector();
        List<String> list = new ArrayList<>();
        ReentrantLock lock = new ReentrantLock();
        detector.registerCollection(list, "list");
        Runnable guardedModify = () -> {
            try (var held = AsyncTestContext.holdingLock(lock)) {
                lock.lock();
                try {
                    list.add("value");
                    detector.recordModification(list, "list", "add");
                } finally {
                    lock.unlock();
                }
            }
        };
        onTwoThreads(guardedModify, guardedModify);

        assertFalse(detector.analyze().hasIssues(),
                "Same ArrayList and the same two threads as the test above; the only difference is "
                        + "that this lock is declared, so it reaches the collection's lockset and "
                        + "covers every mutation. Reporting here would be reporting correct code "
                        + "the caller took the trouble to describe. The agent produces the same "
                        + "members without the declaration, by weaving MONITORENTER.");
    }

    @Test
    @DisplayName("concurrent modification: two different declared locks are still a race")
    void concurrentModificationDetectorFiresWhenEachThreadHoldsItsOwnLock()
            throws InterruptedException {
        ConcurrentModificationDetector detector = new ConcurrentModificationDetector();
        List<String> list = new ArrayList<>();
        ReentrantLock first = new ReentrantLock();
        ReentrantLock second = new ReentrantLock();
        detector.registerCollection(list, "list");
        Runnable underFirst = mutateUnder(detector, list, first);
        Runnable underSecond = mutateUnder(detector, list, second);
        onTwoThreads(underFirst, underSecond);

        assertTrue(detector.analyze().hasIssues(),
                "Both threads held a declared lock, and no single lock covered both mutations, so "
                        + "they never excluded each other. This is the case a model that only "
                        + "asked \"was any lock held\" would get wrong, and it is why the lockset "
                        + "intersects rather than counting.");
    }

    /**
     * Mutates the shared list under {@code lock} and records the mutation whatever the list did.
     *
     * <p>The two callers' locks deliberately do not exclude each other, so the raced
     * {@code ArrayList} itself can corrupt and throw from {@code add}: measured at 5 in 3
     * million collisions, as {@code ArrayIndexOutOfBoundsException: Index 1 out of bounds for
     * length 0}, a stale {@code elementData} read beside the other thread's {@code size} write.
     * That crash is the raced object's symptom, not this eval's subject, and it was #413: the
     * dying worker skipped its recording and the detector was silenced by its own scenario. The
     * mutation attempt happened either way, so it is recorded either way.
     */
    @Test
    @DisplayName("stamped lock: an optimistic read used without validating fires (true positive)")
    void stampedLockDetectorFiresWhenAValidationFailureIsIgnored() throws InterruptedException {
        StampedLockDetector detector = new StampedLockDetector();
        StampedLock lock = new StampedLock();
        detector.registerLock(lock, "config");
        Runnable readAndTrustIt = () -> {
            long stamp = lock.tryOptimisticRead();
            detector.recordOptimisticRead(lock, "config", stamp);
            // A writer intervened, and the value is used anyway: no fallback, no retry.
            detector.recordOptimisticValidation(lock, "config", stamp, false);
        };
        onTwoThreads(readAndTrustIt, readAndTrustIt);

        assertTrue(detector.analyze().hasIssues(),
                "a validation that failed and was never followed by a read lock or a retry means "
                        + "the stale value was used as read, which is the defect this detector names");
    }

    @Test
    @DisplayName("stamped lock: validate-then-readLock stays silent (true negative)")
    void stampedLockDetectorStaysSilentOnTheDocumentedFallback() throws InterruptedException {
        StampedLockDetector detector = new StampedLockDetector();
        StampedLock lock = new StampedLock();
        detector.registerLock(lock, "config");
        Runnable readWithFallback = () -> {
            long stamp = lock.tryOptimisticRead();
            detector.recordOptimisticRead(lock, "config", stamp);
            if (!lock.validate(stamp)) {
                detector.recordOptimisticValidation(lock, "config", stamp, false);
                long readStamp = lock.readLock();
                detector.recordReadLock(lock, "config", readStamp);
                lock.unlockRead(readStamp);
                detector.recordUnlock(lock, "config", readStamp);
            } else {
                detector.recordOptimisticValidation(lock, "config", stamp, true);
            }
        };
        onTwoThreads(readWithFallback, readWithFallback);

        assertFalse(detector.analyze().hasIssues(),
                "validate() returning false and the caller taking the read lock is the canonical "
                        + "StampedLock idiom - the case the class exists for. Until #496 the "
                        + "detector reported every failed validation, so the finding fired "
                        + "stochastically whenever a writer happened to intervene, which is exactly "
                        + "the situation this code handles correctly");
    }

    @Test
    @DisplayName("stamped lock: a write stamp dropped on the early-return path fires with no declaration (true positive)")
    void stampedLockDetectorFiresOnAWriteStampNeverReleased() throws InterruptedException {
        StampedLockDetector detector = new StampedLockDetector();
        StampedLock lock = new StampedLock();
        detector.registerLock(lock, "ledger");
        Runnable writeAndReturnEarly = () -> {
            long stamp = lock.tryWriteLock();
            detector.recordWriteLock(lock, "ledger", stamp);
            if (stamp == 0L) {
                return; // the other thread already holds it, and will hold it forever
            }
            // An early return between writeLock() and unlockWrite() with no finally block.
        };
        onTwoThreads(writeAndReturnEarly, writeAndReturnEarly);

        assertTrue(detector.analyze().hasIssues(),
                "one thread took the write stamp and never released it; the lock is still "
                        + "write-held at analysis and the acquisition was never matched. Until "
                        + "#588 this needed the body to call recordStampNotReleased itself");
    }

    @Test
    @DisplayName("stamped lock: the same write released in a finally block stays silent (true negative)")
    void stampedLockDetectorStaysSilentWhenTheStampIsReleasedInFinally() throws InterruptedException {
        StampedLockDetector detector = new StampedLockDetector();
        StampedLock lock = new StampedLock();
        detector.registerLock(lock, "ledger");
        Runnable writeAndRelease = () -> {
            long stamp = lock.writeLock();
            detector.recordWriteLock(lock, "ledger", stamp);
            try {
                // the write
            } finally {
                lock.unlockWrite(stamp);
                detector.recordUnlock(lock, "ledger", stamp);
            }
        };
        onTwoThreads(writeAndRelease, writeAndRelease);

        assertFalse(detector.analyze().hasIssues(),
                "every write stamp came back and the lock is free: " + detector.analyze());
    }

    @Test
    @DisplayName("stamped lock: a read stamp released again on an error path, while another reader holds, fires (true positive)")
    void stampedLockDetectorFiresOnAReadStampReleasedTwice() throws InterruptedException {
        StampedLockDetector detector = new StampedLockDetector();
        StampedLock lock = new StampedLock();
        detector.registerLock(lock, "index");
        CountDownLatch readerHolds = new CountDownLatch(1);
        CountDownLatch writerDone = new CountDownLatch(1);
        Thread reader = new Thread(() -> readAndReleaseAfter(detector, lock, readerHolds, writerDone));
        reader.start();
        readerHolds.await();

        long stamp = lock.readLock();
        detector.recordReadLock(lock, "index", stamp);
        try {
            // read, then fail
        } finally {
            lock.unlockRead(stamp);
            detector.recordUnlock(lock, "index", stamp);
        }
        // An error handler that releases again, as if the finally block had not run.
        lock.unlockRead(stamp);
        detector.recordUnlock(lock, "index", stamp);
        writerDone.countDown();
        reader.join();

        assertTrue(detector.analyze().hasIssues(),
                "the second release is accepted by the lock and takes the other reader's hold; "
                        + "the lock only throws later, in that reader's thread (#604): " + detector.analyze());
    }

    @Test
    @DisplayName("stamped lock: the same read released once in its finally block stays silent (true negative)")
    void stampedLockDetectorStaysSilentOnAReadStampReleasedOnce() throws InterruptedException {
        StampedLockDetector detector = new StampedLockDetector();
        StampedLock lock = new StampedLock();
        detector.registerLock(lock, "index");
        CountDownLatch readerHolds = new CountDownLatch(1);
        CountDownLatch writerDone = new CountDownLatch(1);
        Thread reader = new Thread(() -> readAndReleaseAfter(detector, lock, readerHolds, writerDone));
        reader.start();
        readerHolds.await();

        long stamp = lock.readLock();
        detector.recordReadLock(lock, "index", stamp);
        try {
            // read, then fail
        } finally {
            lock.unlockRead(stamp);
            detector.recordUnlock(lock, "index", stamp);
        }
        writerDone.countDown();
        reader.join();

        assertFalse(detector.analyze().hasIssues(),
                "each hold released exactly once, by the code that took it: " + detector.analyze());
    }

    /** Takes a read hold, keeps it until {@code release} opens, then releases it. */
    private static void readAndReleaseAfter(StampedLockDetector detector, StampedLock lock,
                                            CountDownLatch holds, CountDownLatch release) {
        long stamp = lock.readLock();
        detector.recordReadLock(lock, "index", stamp);
        holds.countDown();
        try {
            release.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            lock.unlockRead(stamp);
            detector.recordUnlock(lock, "index", stamp);
        } catch (IllegalMonitorStateException holdAlreadyTaken) {
            // The symptom of the other thread's double release, far from its cause.
        }
    }

    private static Runnable mutateUnder(ConcurrentModificationDetector detector,
                                        List<String> list, ReentrantLock lock) {
        return () -> {
            try (var held = AsyncTestContext.holdingLock(lock)) {
                lock.lock();
                try {
                    try {
                        list.add("value");
                    } catch (RuntimeException corruptedByTheRace) {
                        // Expected rarely; see the javadoc above.
                    }
                    detector.recordModification(list, "list", "add");
                } finally {
                    lock.unlock();
                }
            }
        };
    }

    @Test
    @DisplayName("resource leak: opening without closing fires (true positive)")
    void resourceLeakDetectorFiresOnAnUnclosedResource() throws InterruptedException {
        ResourceLeakDetector detector = new ResourceLeakDetector();
        Object connection = new Object();
        detector.registerResource(connection, "db", "Connection");
        Runnable leak = () -> detector.recordResourceOpened(connection, "db");
        onTwoThreads(leak, leak);

        assertTrue(detector.analyze().hasIssues(),
                "two opens and no close is the leak this detector exists for");
    }

    @Test
    @DisplayName("resource leak: the try-with-resources twin stays silent (true negative)")
    void resourceLeakDetectorStaysSilentWhenEveryOpenIsClosed() throws InterruptedException {
        ResourceLeakDetector detector = new ResourceLeakDetector();
        Object connection = new Object();
        detector.registerResource(connection, "db", "Connection");
        Runnable balanced = () -> {
            detector.recordResourceOpened(connection, "db");
            detector.recordResourceClosed(connection, "db");
        };
        onTwoThreads(balanced, balanced);

        assertFalse(detector.analyze().hasIssues(),
                "opens and closes balance and nothing is open at analysis time, so the detector "
                        + "distinguishes the correct idiom from the leak rather than counting how "
                        + "many threads touched the resource");
    }

    @Test
    @DisplayName("interrupt: swallowing InterruptedException fires (true positive)")
    void interruptMonitorFiresWhenTheFlagIsNeverRestored() throws InterruptedException {
        InterruptMonitor monitor = new InterruptMonitor();
        Runnable swallow = () -> monitor.recordInterruptException(new InterruptedException("caught"));
        onTwoThreads(swallow, swallow);

        assertTrue(monitor.analyze().hasIssues(),
                "catching InterruptedException without restoring the flag loses the cancellation "
                        + "signal for every caller above this frame");
    }

    @Test
    @DisplayName("interrupt: the catch-and-restore twin stays silent (true negative)")
    void interruptMonitorStaysSilentWhenTheFlagIsRestored() throws InterruptedException {
        InterruptMonitor monitor = new InterruptMonitor();
        Runnable restore = () -> {
            monitor.recordInterruptException(new InterruptedException("caught"));
            monitor.recordInterruptRestored();
        };
        onTwoThreads(restore, restore);

        assertFalse(monitor.analyze().hasIssues(),
                "catch-and-restore is the idiom this detector's own fix advice recommends, so it "
                        + "must not be reported as an ignored interrupt");
    }

    @Test
    @DisplayName("uncaught handler: a thread that throws with no handler fires (true positive)")
    void uncaughtExceptionHandlerDetectorFiresWhenNoHandlerIsInstalled() throws InterruptedException {
        UncaughtExceptionHandlerDetector detector = new UncaughtExceptionHandlerDetector();
        Runnable throwWithoutHandler = () -> {
            detector.recordThreadStart(Thread.currentThread());
            detector.recordUncaughtException(Thread.currentThread(), new IllegalStateException("boom"));
        };
        onTwoThreads(throwWithoutHandler, throwWithoutHandler);

        assertTrue(detector.analyze().hasIssues(),
                "a worker that dies with no custom handler prints to stderr and the submitter "
                        + "never learns the task failed");
    }

    @Test
    @DisplayName("uncaught handler: the same failure with a handler installed stays silent (true negative)")
    void uncaughtExceptionHandlerDetectorStaysSilentWhenAHandlerIsInstalled()
            throws InterruptedException {
        UncaughtExceptionHandlerDetector detector = new UncaughtExceptionHandlerDetector();
        Runnable throwWithHandler = () -> {
            Thread.currentThread().setUncaughtExceptionHandler((thread, error) -> { /* observed */ });
            detector.recordThreadStart(Thread.currentThread());
            detector.recordUncaughtException(Thread.currentThread(), new IllegalStateException("boom"));
        };
        onTwoThreads(throwWithHandler, throwWithHandler);

        assertFalse(detector.analyze().hasIssues(),
                "the same exception on a thread whose handler will see it is handled code; a "
                        + "detector that still fired here would be reporting the exception rather "
                        + "than the missing handler");
    }

    @Test
    @DisplayName("completion leak: a future nobody completes fires (true positive)")
    void completionLeakDetectorFiresOnAFutureThatIsNeverCompleted() throws InterruptedException {
        CompletableFutureCompletionLeakDetector detector = new CompletableFutureCompletionLeakDetector();
        CompletableFuture<String> future = new CompletableFuture<>();
        Runnable create = () -> detector.recordFutureCreated(future, "future");
        onTwoThreads(create, create);

        assertTrue(detector.analyze().hasIssues(),
                "a future created and never completed leaves every caller awaiting it parked");
    }

    @Test
    @DisplayName("completion leak: the completed twin stays silent (true negative)")
    void completionLeakDetectorStaysSilentWhenTheFutureIsCompleted() throws InterruptedException {
        CompletableFutureCompletionLeakDetector detector = new CompletableFutureCompletionLeakDetector();
        CompletableFuture<String> future = new CompletableFuture<>();
        Runnable createAndComplete = () -> {
            detector.recordFutureCreated(future, "future");
            future.complete("value");
            detector.recordFutureCompleted(future, "future");
        };
        onTwoThreads(createAndComplete, createAndComplete);

        assertFalse(detector.analyze().hasIssues(),
                "a future both threads see completed is not leaked, and completing it twice is "
                        + "not this detector's concern");
    }

    @Test
    @DisplayName("thread leak: a thread started and never joined fires (true positive)")
    void threadLeakDetectorFiresOnAThreadStillAlive() throws InterruptedException {
        ThreadLeakDetector detector = new ThreadLeakDetector();
        CountDownLatch release = new CountDownLatch(1);
        Thread leaked = new Thread(() -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "leaked-worker");
        leaked.setDaemon(true);
        try {
            leaked.start();
            detector.recordThreadStart(leaked, "leaked-worker");

            assertTrue(detector.analyzeLeaks().hasIssues(),
                    "a thread started by the test body and still alive when the run ends outlives "
                            + "the test that created it");
        } finally {
            release.countDown();
            leaked.join(2_000);
        }
    }

    @Test
    @DisplayName("thread leak: the joined twin stays silent (true negative)")
    void threadLeakDetectorStaysSilentWhenTheThreadTerminated() throws InterruptedException {
        ThreadLeakDetector detector = new ThreadLeakDetector();
        Thread worker = new Thread(() -> { /* returns immediately */ }, "joined-worker");
        worker.start();
        detector.recordThreadStart(worker, "joined-worker");
        worker.join(2_000);
        detector.recordThreadEnd(worker);

        assertFalse(detector.analyzeLeaks().hasIssues(),
                "a thread that was joined and recorded as ended is not a leak; auto mode, which "
                        + "watches the global thread count, is off unless enableAutoMode() is called");
    }

    // ---- LockDowngradeDetector ----

    @Test
    @DisplayName("lock downgrade: releasing write before taking read, with a writer in the gap, fires (#355)")
    void lockDowngradeFiresWhenAWriterIsObservedInsideTheGap() throws InterruptedException {
        LockDowngradeDetector detector = new LockDowngradeDetector();
        java.util.concurrent.locks.ReentrantReadWriteLock lock =
                new java.util.concurrent.locks.ReentrantReadWriteLock();

        detector.recordWriteLockAcquired(lock, "store");
        detector.recordWriteLockReleased(lock, "store");     // the gap opens
        Thread interloper = new Thread(() -> {
            detector.recordWriteLockAcquired(lock, "store"); // and is used
            detector.recordWriteLockReleased(lock, "store");
        }, "interloper");
        interloper.start();
        interloper.join(5_000);
        detector.recordReadLockAcquired(lock, "store");      // the gap closes
        detector.recordReadLockReleased(lock, "store");

        assertTrue(detector.analyze().hasIssues(),
                "the lock was free between the write release and the read acquire, and another "
                        + "thread wrote in it; the read need not return what the writer wrote");
    }

    @Test
    @DisplayName("lock downgrade: the correct downgrade stays silent however contended (#355)")
    void lockDowngradeStaysSilentOnTheCorrectDowngrade() throws InterruptedException {
        LockDowngradeDetector detector = new LockDowngradeDetector();
        java.util.concurrent.locks.ReentrantReadWriteLock lock =
                new java.util.concurrent.locks.ReentrantReadWriteLock();

        detector.recordWriteLockAcquired(lock, "store");
        detector.recordReadLockAcquired(lock, "store");      // read taken while write is held
        detector.recordWriteLockReleased(lock, "store");
        Thread interloper = new Thread(() -> {
            detector.recordWriteLockAcquired(lock, "store");
            detector.recordWriteLockReleased(lock, "store");
        }, "interloper");
        interloper.start();
        interloper.join(5_000);
        detector.recordReadLockReleased(lock, "store");

        assertFalse(detector.analyze().hasIssues(),
                "there is no moment at which the downgrading thread holds neither lock, so no "
                        + "gap exists for a writer to enter: " + detector.analyze());
    }

    @Test
    @DisplayName("lock downgrade: the same shape with nobody in the gap stays silent (pinned false negative)")
    void lockDowngradeStaysSilentWithoutAnObservedWriter() {
        LockDowngradeDetector detector = new LockDowngradeDetector();
        java.util.concurrent.locks.ReentrantReadWriteLock lock =
                new java.util.concurrent.locks.ReentrantReadWriteLock();

        detector.recordWriteLockAcquired(lock, "store");
        detector.recordWriteLockReleased(lock, "store");
        detector.recordReadLockAcquired(lock, "store");
        detector.recordReadLockReleased(lock, "store");

        assertFalse(detector.analyze().hasIssues(),
                "a write, a release and a later read is also what correct code produces when "
                        + "the read is unrelated, and the records cannot tell the two apart. "
                        + "This false negative buys the absence of a finding on correct code; "
                        + "if the detector ever learns to distinguish them, flip this assertion "
                        + "and update detector-accuracy-eval.md");
    }

    // ---- ConstructorSafetyValidator ----

    @Test
    @DisplayName("constructor safety: an object another thread reaches mid-construction fires (true positive)")
    void constructorSafetyFiresOnPublicationDuringConstruction() throws InterruptedException {
        ConstructorSafetyValidator validator = new ConstructorSafetyValidator();
        java.util.concurrent.atomic.AtomicReference<Object> published =
                new java.util.concurrent.atomic.AtomicReference<>();
        CountDownLatch seen = new CountDownLatch(1);

        Thread reader = new Thread(() -> {
            Object escaped;
            while ((escaped = published.get()) == null) {
                Thread.onSpinWait();
            }
            validator.recordFieldAccess(escaped, "name", System.nanoTime());
            seen.countDown();
        }, "constructor-safety-reader");
        reader.setDaemon(true);
        reader.start();

        // Inside a real constructor: the reference escapes before construction ends.
        new ConstructorSafetySubject(validator, self -> {
            published.set(self);
            try {
                assertTrue(seen.await(5, java.util.concurrent.TimeUnit.SECONDS),
                        "the reader thread must have run before this assertion means anything");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, true);
        reader.join(2_000);

        assertTrue(validator.validateConstructorSafety().hasIssues(),
                "another thread read a field of the object before its constructor returned; "
                        + "that is unsafe publication, the finding this validator exists for");
    }

    @Test
    @DisplayName("constructor safety: an ordinary fast constructor stays silent (true negative, #357)")
    void constructorSafetyStaysSilentOnAnOrdinaryConstructor() throws InterruptedException {
        ConstructorSafetyValidator validator = new ConstructorSafetyValidator();

        // A constructor that assigns a few fields, instrumented start and end, and read only
        // after it returned. This completes well inside a microsecond, which used to be
        // reported as "possibly incomplete construction" on every ordinary object.
        ConstructorSafetySubject settled = new ConstructorSafetySubject(validator, self -> { }, true);

        Thread reader = new Thread(
                () -> validator.recordFieldAccess(settled, "name", System.nanoTime()),
                "constructor-safety-late-reader");
        reader.start();
        reader.join(2_000);

        ConstructorSafetyValidator.ConstructorSafetyReport report =
                validator.validateConstructorSafety();
        assertFalse(report.hasIssues(),
                "a read after the constructor returned is not unsafe publication. Report:\n" + report);
        assertTrue(report.possiblyIncompleteConstructions.isEmpty(),
                "elapsed time cannot tell a completed construction from an incomplete one, and "
                        + "this one demonstrably completed. Report:\n" + report);
    }

    // ---- ThreadLocalMonitor ----

    @Test
    @DisplayName("thread local: set on two threads and never removed fires (true positive)")
    void threadLocalMonitorFiresOnSetWithoutRemove() throws InterruptedException {
        ThreadLocalMonitor monitor = new ThreadLocalMonitor();
        ThreadLocal<String> requestUser = new ThreadLocal<>();
        Runnable setOnly = () -> {
            requestUser.set("user-" + Thread.currentThread().threadId());
            monitor.recordThreadLocalInit(requestUser, "REQUEST_USER");
        };
        onTwoThreads(setOnly, setOnly);

        assertTrue(monitor.analyzeThreadLocalLeaks().hasIssues(),
                "a ThreadLocal set and never removed outlives its task on a pooled thread");
    }

    @Test
    @DisplayName("thread local: the remove()-in-finally twin stays silent (true negative)")
    void threadLocalMonitorStaysSilentWhenRemovedInFinally() throws InterruptedException {
        ThreadLocalMonitor monitor = new ThreadLocalMonitor();
        ThreadLocal<String> requestUser = new ThreadLocal<>();
        Runnable setAndRemove = () -> {
            requestUser.set("user-" + Thread.currentThread().threadId());
            monitor.recordThreadLocalInit(requestUser, "REQUEST_USER");
            try {
                requestUser.get();
            } finally {
                requestUser.remove();
                monitor.recordThreadLocalCleanup(requestUser);
            }
        };
        onTwoThreads(setAndRemove, setAndRemove);

        assertFalse(monitor.analyzeThreadLocalLeaks().hasIssues(),
                "every set was matched by a remove() in a finally block; there is no leak to "
                        + "report. Report:\n" + monitor.analyzeThreadLocalLeaks());
    }

    // ---- CyclicBarrierDetector ----

    @Test
    @DisplayName("cyclic barrier: a barrier left a party short with untimed waiters parked fires (true positive)")
    void cyclicBarrierFiresWhenLeftAPartyShort() throws Exception {
        CyclicBarrierDetector detector = new CyclicBarrierDetector();
        CyclicBarrier barrier = new CyclicBarrier(3);
        detector.registerBarrier(barrier, "party-short", 3);

        Thread p1 = new Thread(() -> {
            detector.recordArrival(barrier);
            detector.recordAwait(barrier);
            try {
                barrier.await();
            } catch (Exception ignored) {
            }
        });
        Thread p2 = new Thread(() -> {
            detector.recordArrival(barrier);
            detector.recordAwait(barrier);
            try {
                barrier.await();
            } catch (Exception ignored) {
            }
        });
        p1.setDaemon(true);
        p2.setDaemon(true);
        p1.start();
        p2.start();

        // The detector reads the waiters' thread state, so wait until both are parked, not only counted.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while ((barrier.getNumberWaiting() < 2
                || p1.getState() != Thread.State.WAITING || p2.getState() != Thread.State.WAITING)
                && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(2, barrier.getNumberWaiting(), "premise: two parties waiting");

        CyclicBarrierDetector.CyclicBarrierReport report = detector.analyze();
        assertTrue(report.hasIssues(),
                "a three-party barrier with only two parties arrived is left a party short: " + report);
        assertTrue(report.getStrandedBarriers().contains(barrier));
        assertEquals(2, report.getWaitingParties(barrier));

        barrier.reset();
        p1.join(1000);
        p2.join(1000);
    }

    @Test
    @DisplayName("cyclic barrier: all parties arrive and trip stays silent (true negative)")
    void cyclicBarrierSilentWhenAllPartiesArriveAndTrip() throws Exception {
        CyclicBarrierDetector detector = new CyclicBarrierDetector();
        CyclicBarrier barrier = new CyclicBarrier(2);
        detector.registerBarrier(barrier, "healthy", 2);

        Thread p1 = new Thread(() -> {
            detector.recordArrival(barrier);
            detector.recordAwait(barrier);
            try {
                barrier.await();
                detector.recordBarrierComplete(barrier);
            } catch (Exception ignored) {
            }
        });
        Thread p2 = new Thread(() -> {
            detector.recordArrival(barrier);
            detector.recordAwait(barrier);
            try {
                barrier.await();
                detector.recordBarrierComplete(barrier);
            } catch (Exception ignored) {
            }
        });
        p1.start();
        p2.start();
        p1.join(5000);
        p2.join(5000);

        CyclicBarrierDetector.CyclicBarrierReport report = detector.analyze();
        assertFalse(report.hasIssues(),
                "every party arrived and the barrier tripped, so no issue: " + report);
    }

    /** A two-party barrier broken for real by a timed await nobody can join. */
    private static CyclicBarrier brokenTwoPartyBarrier() {
        CyclicBarrier barrier = new CyclicBarrier(2);
        try {
            barrier.await(1, TimeUnit.NANOSECONDS);
        } catch (java.util.concurrent.TimeoutException expected) {
            // the break is the premise
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        assertTrue(barrier.isBroken(), "premise: a timed-out await breaks the barrier");
        return barrier;
    }

    /** Awaits a broken barrier as a party would: record, await, catch the break, record it. */
    private static void awaitBroken(CyclicBarrierDetector detector, CyclicBarrier barrier) {
        detector.recordArrival(barrier);
        detector.recordAwait(barrier);
        try {
            barrier.await();
        } catch (java.util.concurrent.BrokenBarrierException e) {
            detector.recordBroken(barrier);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    @DisplayName("cyclic barrier: each party coming back to a barrier it saw broken, no reset between, fires (true positive, #665)")
    void cyclicBarrierFiresWhenAPartyReusesABarrierItSawBroken() throws InterruptedException {
        CyclicBarrierDetector detector = new CyclicBarrierDetector();
        CyclicBarrier barrier = brokenTwoPartyBarrier();
        detector.registerBarrier(barrier, "reused-after-break", 2);

        Runnable retries = () -> {
            awaitBroken(detector, barrier);
            awaitBroken(detector, barrier);   // the bug: back again, nobody reset it
        };
        onTwoThreads(retries, retries);

        CyclicBarrierDetector.CyclicBarrierReport report = detector.analyze();
        assertTrue(report.getReuseAfterBrokenBarriers().contains(barrier),
                "a second arrival at a barrier the party already saw broken fails again: " + report);
    }

    @Test
    @DisplayName("cyclic barrier: each party arriving once at a cancelled barrier and dropping it, no reset, stays silent (true negative, #665)")
    void cyclicBarrierSilentWhenLatePartiesDropACancelledBarrier() throws InterruptedException {
        CyclicBarrierDetector detector = new CyclicBarrierDetector();
        CyclicBarrier barrier = brokenTwoPartyBarrier();
        detector.registerBarrier(barrier, "cancelled-and-dropped", 2);

        Runnable dropsIt = () -> awaitBroken(detector, barrier);   // and never comes back
        onTwoThreads(dropsIt, dropsIt);

        CyclicBarrierDetector.CyclicBarrierReport report = detector.analyze();
        assertFalse(report.hasIssues(),
                "a barrier broken to cancel its parties and then dropped is correct: " + report);
    }

    // ---- ExchangerDetector ----

    @Test
    @DisplayName("exchanger: an odd caller left blocked in an untimed exchange fires (true positive)")
    void exchangerFiresWhenAnOddCallerIsLeftWithoutAPartner() throws InterruptedException {
        ExchangerDetector detector = new ExchangerDetector();
        java.util.concurrent.Exchanger<String> exchanger = new java.util.concurrent.Exchanger<>();
        detector.registerExchanger(exchanger, "sync");

        Runnable untimed = () -> {
            detector.recordExchangeStart(exchanger, "sync");
            try {
                detector.recordExchangeComplete(exchanger, "sync", exchanger.exchange("payload"));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // this test's cleanup, after the analysis
            }
        };
        onTwoThreads(untimed, untimed);

        // The bug: a third caller of an exchange that has no timeout, with nobody left to pair with.
        Thread odd = new Thread(untimed, "odd-exchanger-caller");
        odd.setDaemon(true);
        odd.start();
        try {
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            while (odd.getState() != Thread.State.WAITING) {
                assertTrue(System.nanoTime() < deadline, "the odd caller never parked in exchange()");
                Thread.sleep(5);
            }
            assertTrue(detector.analyze().hasIssues(),
                    "the third caller is parked in exchange() for good, which is the orphaned "
                            + "rendezvous this detector exists to report. Report: "
                            + detector.analyze());
        } finally {
            odd.interrupt();
            odd.join(2_000);
        }
    }

    @Test
    @DisplayName("exchanger: the twin whose odd caller times out and handles it stays silent (true negative)")
    void exchangerStaysSilentWhenTheOddCallerHandlesItsTimeout() throws InterruptedException {
        ExchangerDetector detector = new ExchangerDetector();
        java.util.concurrent.Exchanger<String> exchanger = new java.util.concurrent.Exchanger<>();
        detector.registerExchanger(exchanger, "sync");

        Runnable timed = () -> {
            detector.recordExchangeStart(exchanger, "sync");
            try {
                detector.recordExchangeComplete(exchanger, "sync",
                        exchanger.exchange("payload", 20, java.util.concurrent.TimeUnit.MILLISECONDS));
            } catch (java.util.concurrent.TimeoutException e) {
                detector.recordTimeout(exchanger); // the fix: give up, and say so
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        onTwoThreads(timed, timed);
        timed.run(); // the same odd caller, which now cannot be left behind

        assertFalse(detector.analyze().hasIssues(),
                "every exchange ended: the pair completed and the odd caller timed out and handled "
                        + "it, which is the report's own prescribed fix (#585). Report: "
                        + detector.analyze());
    }

    @Test
    @DisplayName("countdown latch: a worker that never signals makes the waiter time out (true positive)")
    void countDownLatchFiresWhenAWorkerNeverSignals() throws InterruptedException {
        CountDownLatchDetector detector = new CountDownLatchDetector();
        CountDownLatch startup = new CountDownLatch(2);
        detector.registerLatch(startup, "startup", 2);

        Runnable signals = () -> {
            detector.recordCountDown(startup);
            startup.countDown();
        };
        Runnable forgets = () -> { }; // the bug: this worker never reports itself ready
        onTwoThreads(signals, forgets);

        boolean fell = startup.await(20, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertFalse(fell, "one countDown of two arrived, so the latch cannot reach zero");
        detector.recordTimeout(startup);

        assertTrue(detector.analyze().hasIssues(),
                "a latch awaited to expiry and never counted down to zero is the coordination "
                        + "failure this detector exists to report");
    }

    @Test
    @DisplayName("countdown latch: the twin that signals late stays silent (true negative)")
    void countDownLatchStaysSilentWhenTheLatchOnlyFellLate() throws InterruptedException {
        CountDownLatchDetector detector = new CountDownLatchDetector();
        CountDownLatch startup = new CountDownLatch(2);
        detector.registerLatch(startup, "startup", 2);

        // The waiter gives up before the workers have run. Nothing is wrong here: the wait was
        // simply shorter than the start-up it was waiting for.
        assertFalse(startup.await(1, java.util.concurrent.TimeUnit.MILLISECONDS),
                "neither worker has run yet");
        detector.recordTimeout(startup);

        Runnable signals = () -> {
            detector.recordCountDown(startup);
            startup.countDown();
        };
        onTwoThreads(signals, signals);

        assertTrue(startup.await(1, java.util.concurrent.TimeUnit.SECONDS),
                "both workers signalled, so the second wait completes");
        detector.recordAwaitSuccess(startup);

        assertFalse(detector.analyze().hasIssues(),
                "the latch reached zero, which a later await proved. A CountDownLatch only "
                        + "counts down and never blocks again once it is at zero, so the earlier "
                        + "timeout was a wait that started too early rather than a countDown() "
                        + "that never came (#477). Report: " + detector.analyze());
    }

    /**
     * Starts a consumer that waits on {@code notEmpty} until {@code ready[0]}, recording each
     * await and its exit, and returns once the consumer is inside its first await. Every read and
     * write of {@code ready} happens under {@code lock}.
     */
    private static Thread parkedConsumer(ConditionVariableDetector detector, ReentrantLock lock,
            java.util.concurrent.locks.Condition notEmpty, boolean[] ready) throws InterruptedException {
        CountDownLatch waiting = new CountDownLatch(1);
        Thread consumer = new Thread(() -> {
            lock.lock();
            try {
                while (!ready[0]) {
                    detector.recordAwait(notEmpty, "not-empty");
                    waiting.countDown();
                    boolean signalled = notEmpty.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    detector.recordAwaitExit(notEmpty, "not-empty", !signalled);
                    if (!signalled) {
                        return;
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                lock.unlock();
            }
        });
        consumer.setDaemon(true);
        consumer.start();
        assertTrue(waiting.await(10, java.util.concurrent.TimeUnit.SECONDS), "consumer never waited");
        lock.lock();
        lock.unlock();
        return consumer;
    }

    @Test
    @DisplayName("condition variable, registered without its lock: the stranded consumer is a note, not a finding (pinned false negative, #666)")
    void conditionVariableWithoutItsLockOnlyNotesTheStrandedConsumer() throws InterruptedException {
        ConditionVariableDetector detector = new ConditionVariableDetector();
        ReentrantLock lock = new ReentrantLock();
        java.util.concurrent.locks.Condition notEmpty = lock.newCondition();
        java.util.concurrent.locks.Condition notFull = lock.newCondition();
        detector.registerCondition(notEmpty, "not-empty");
        detector.registerCondition(notFull, "not-full");
        boolean[] ready = {false};

        Thread consumer = parkedConsumer(detector, lock, notEmpty, ready);
        lock.lock();   // acquirable only once the consumer's await has released it
        try {
            ready[0] = true;
            detector.recordSignal(notFull, "not-full", false);   // the bug: nobody waits on notFull
            notFull.signal();
        } finally {
            lock.unlock();
        }

        try {
            var report = detector.analyze();
            assertFalse(report.hasIssues(),
                    "without the lock only the body's records say the consumer waits, so the "
                            + "stranded consumer is a note; register the lock and predicate to have it "
                            + "decided (#666). Report:\n" + report);
            assertTrue(report.toString().contains("still waiting at analysis"), report.toString());
        } finally {
            consumer.interrupt();
            consumer.join();
        }
    }

    @Test
    @DisplayName("condition variable: the twin that signals the consumer's condition stays silent (true negative)")
    void conditionVariableStaysSilentWhenTheProducerSignalsTheRightCondition() throws InterruptedException {
        ConditionVariableDetector detector = new ConditionVariableDetector();
        ReentrantLock lock = new ReentrantLock();
        java.util.concurrent.locks.Condition notEmpty = lock.newCondition();
        java.util.concurrent.locks.Condition notFull = lock.newCondition();
        detector.registerCondition(notEmpty, "not-empty");
        detector.registerCondition(notFull, "not-full");
        boolean[] ready = {false};

        Thread consumer = parkedConsumer(detector, lock, notEmpty, ready);
        lock.lock();
        try {
            ready[0] = true;
            detector.recordSignal(notEmpty, "not-empty", false);
            notEmpty.signal();
            // A second producer signalling with nobody waiting is ordinary predicate-guarded code.
            detector.recordSignal(notFull, "not-full", true);
            notFull.signalAll();
        } finally {
            lock.unlock();
        }
        consumer.join();

        var report = detector.analyze();
        assertFalse(report.hasIssues(),
                "the consumer was woken by the signal on its own condition and saw the item; a "
                        + "signal into an empty condition is not a lost wakeup (#583). Report:\n"
                        + report);
    }

    @Test
    @DisplayName("phaser: two workers leave a phaser created for one party (true positive)")
    void phaserFiresWhenAWorkerArrivesAfterThePartiesRanOut() throws InterruptedException {
        PhaserDetector detector = new PhaserDetector();
        java.util.concurrent.Phaser done = new java.util.concurrent.Phaser(1);   // the bug: one party for two workers
        detector.registerPhaser(done, "done", 1);

        // The workers leave one after the other. Colliding on a barrier would not make the
        // defect more visible: a second arrival inside the first one's advance window throws
        // IllegalStateException into the body, which the runner already reports, instead of
        // returning the negative phase this detector reads.
        Runnable finish = () -> detector.recordArrival(done, done.arriveAndDeregister());
        Thread first = new Thread(finish, "first-worker");
        first.start();
        first.join();
        Thread second = new Thread(finish, "second-worker");
        second.start();
        second.join();

        assertTrue(done.isTerminated(), "the first deregistration took the count to zero");
        var report = detector.analyze();
        assertTrue(report.hasIssues(),
                "the second worker's arriveAndDeregister returned a negative phase: the phaser had "
                        + "already ended, so that worker was never coordinated with. Report:\n"
                        + report);
    }

    @Test
    @DisplayName("phaser: the twin created for both workers ends in termination and stays silent (true negative)")
    void phaserStaysSilentWhenEveryWorkerIsCounted() throws InterruptedException {
        PhaserDetector detector = new PhaserDetector();
        java.util.concurrent.Phaser done = new java.util.concurrent.Phaser(2);
        detector.registerPhaser(done, "done", 2);

        Runnable finish = () -> detector.recordArrival(done, done.arriveAndDeregister());
        onTwoThreads(finish, finish);

        assertTrue(done.isTerminated(), "the last deregistration terminates the phaser");
        detector.recordTermination(done);
        var report = detector.analyze();
        assertFalse(report.hasIssues(),
                "both workers were counted and both left; termination at zero parties is how a "
                        + "phaser ends, not a finding (#587). Report:\n" + report);
    }

    /**
     * Runs a consumer that waits on {@code monitor} for {@code ready[0]}, guarded by {@code while}
     * or by {@code if}, and records each wait and its return. Nobody notifies until the consumer
     * has returned unsignalled at least once, so the only difference between the two runs is
     * whether that return is re-checked.
     */
    private static void wakeupConsumer(WakeupDetector detector, Object monitor, boolean[] ready,
            boolean loop) throws InterruptedException {
        CountDownLatch returnedOnce = new CountDownLatch(1);
        Thread consumer = new Thread(() -> {
            synchronized (monitor) {
                boolean first = true;
                while (!ready[0] && (loop || first)) {
                    first = false;
                    detector.recordWaitEnter(monitor);
                    try {
                        monitor.wait(5);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    detector.recordWaitExit(monitor, ready[0]);
                    returnedOnce.countDown();
                }
            }
        });
        consumer.setDaemon(true);
        consumer.start();
        assertTrue(returnedOnce.await(10, java.util.concurrent.TimeUnit.SECONDS),
                "consumer never returned from wait");
        synchronized (monitor) {
            ready[0] = true;
            detector.recordNotify(monitor, true);
            monitor.notifyAll();
        }
        consumer.join(java.util.concurrent.TimeUnit.SECONDS.toMillis(10));
        assertFalse(consumer.isAlive(), "consumer did not finish");
    }

    @Test
    @DisplayName("wakeup: an if-guarded wait returns with no notify and the consumer proceeds (true positive)")
    void wakeupFiresWhenAnIfGuardProceedsOnAnUnsignalledReturn() throws InterruptedException {
        WakeupDetector detector = new WakeupDetector();
        wakeupConsumer(detector, new Object(), new boolean[] {false}, false);

        var report = detector.analyzeWakeups();
        assertTrue(report.hasIssues(),
                "the consumer's wait returned before anyone notified and the if guard let it go "
                        + "on with the flag still false. Report:\n" + report);
    }

    @Test
    @DisplayName("wakeup: the while-loop twin waits again after the same return and stays silent (true negative)")
    void wakeupStaysSilentWhenTheWhileLoopWaitsAgain() throws InterruptedException {
        WakeupDetector detector = new WakeupDetector();
        Object monitor = new Object();
        boolean[] ready = {false};
        wakeupConsumer(detector, monitor, ready, true);
        // A second producer notifying with nobody waiting is ordinary flag-guarded code.
        synchronized (monitor) {
            detector.recordNotify(monitor, true);
            monitor.notifyAll();
        }

        var report = detector.analyzeWakeups();
        assertFalse(report.hasIssues(),
                "every unsignalled return was followed by another wait, and a notify into an "
                        + "empty monitor is not a lost wakeup (#590). Report:\n" + report);
    }

    /** Keeps the calling timer task busy until the wall clock is strictly past {@code instantMs}. */
    private static void holdTimerThreadUntilPast(long instantMs) {
        while (System.currentTimeMillis() <= instantMs) {
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @Test
    @DisplayName("timer: a task that falls due while another holds the only thread is reported (true positive)")
    void timerDetectorFiresOnATaskStarvedByAnotherOnTheSameThread() throws InterruptedException {
        TimerDetector detector = new TimerDetector();
        java.util.Timer timer = new java.util.Timer("eval-starved", true);
        try {
            detector.registerTimer(timer, "eval-timer");
            CountDownLatch reminderRan = new CountDownLatch(1);
            java.util.TimerTask reminder = new java.util.TimerTask() {
                @Override
                public void run() {
                    detector.recordTaskRun(timer, "eval-timer", this, "reminder");
                    detector.recordTaskComplete(timer, "eval-timer", "reminder");
                    reminderRan.countDown();
                }
            };
            timer.schedule(new java.util.TimerTask() {
                @Override
                public void run() {
                    detector.recordTaskRun(timer, "eval-timer", this, "report");
                    timer.schedule(reminder, 2);
                    // The bug: slow work on the timer's one thread, past the reminder's due time.
                    holdTimerThreadUntilPast(reminder.scheduledExecutionTime());
                    detector.recordTaskComplete(timer, "eval-timer", "report");
                }
            }, 0);
            assertTrue(reminderRan.await(10, java.util.concurrent.TimeUnit.SECONDS));

            assertTrue(detector.analyze().hasIssues(),
                    "the reminder fell due while the report still held the timer thread, and waited "
                            + "for it. Report: " + detector.analyze());
        } finally {
            timer.cancel();
        }
    }

    @Test
    @DisplayName("timer: a slow task with nothing falling due behind it stays silent (true negative)")
    void timerDetectorStaysSilentOnASlowTaskThatStarvesNobody() throws InterruptedException {
        TimerDetector detector = new TimerDetector();
        java.util.Timer timer = new java.util.Timer("eval-alone", true);
        try {
            detector.registerTimer(timer, "eval-timer");
            CountDownLatch done = new CountDownLatch(1);
            timer.schedule(new java.util.TimerTask() {
                @Override
                public void run() {
                    detector.recordTaskRun(timer, "eval-timer", this, "report");
                    // The same slow work, standing in for a GC pause too: longer than the 100 ms
                    // the detector used to call long-running, with no other task scheduled.
                    holdTimerThreadUntilPast(System.currentTimeMillis() + 150);
                    detector.recordTaskComplete(timer, "eval-timer", "report");
                    done.countDown();
                }
            }, 0);
            assertTrue(done.await(10, java.util.concurrent.TimeUnit.SECONDS));

            assertFalse(detector.analyze().hasIssues(),
                    "no task fell due while the report ran, so none waited for it; a duration is not "
                            + "starvation (#575). Report: " + detector.analyze());
        } finally {
            timer.cancel();
        }
    }

    @Test
    @DisplayName("condition variable, lock but no predicate: a consumer the lock shows parked is a note, not a finding (pinned false negative, #666)")
    void conditionVariableWithItsLockOnlyNotesAConsumerTheLockShowsParked() throws InterruptedException {
        ConditionVariableDetector detector = new ConditionVariableDetector();
        ReentrantLock lock = new ReentrantLock();
        java.util.concurrent.locks.Condition notEmpty = lock.newCondition();
        java.util.concurrent.locks.Condition notFull = lock.newCondition();
        detector.registerCondition(lock, notEmpty, "not-empty");
        detector.registerCondition(lock, notFull, "not-full");
        boolean[] ready = {false};

        Thread consumer = parkedConsumer(detector, lock, notEmpty, ready);
        lock.lock();
        try {
            ready[0] = true;
            detector.recordSignal(notFull, "not-full", false);   // the bug: nobody waits on notFull
            notFull.signal();
        } finally {
            lock.unlock();
        }

        try {
            var report = detector.analyze();
            assertFalse(report.hasIssues(),
                    "an idle consumer parks the same way, so without the predicate the lock's count "
                            + "is a note (#666). Report:\n" + report);
            assertTrue(report.toString().contains("read from the lock"),
                    "the note still says what the lock showed (#592). Report:\n" + report);
        } finally {
            consumer.interrupt();
            consumer.join();
        }
    }

    @Test
    @DisplayName("condition variable, predicate registered: a consumer parked while predicate holds fires (true positive)")
    void conditionVariableWithPredicateFiresWhenParkedWhilePredicateHolds() throws InterruptedException {
        ConditionVariableDetector detector = new ConditionVariableDetector();
        ReentrantLock lock = new ReentrantLock();
        java.util.concurrent.locks.Condition notEmpty = lock.newCondition();
        java.util.concurrent.locks.Condition notFull = lock.newCondition();
        boolean[] ready = {false};
        detector.registerCondition(lock, notEmpty, () -> ready[0], "not-empty");
        detector.registerCondition(lock, notFull, "not-full");

        Thread consumer = parkedConsumer(detector, lock, notEmpty, ready);
        lock.lock();
        try {
            ready[0] = true;
            detector.recordSignal(notFull, "not-full", false);   // the bug: nobody waits on notFull
            notFull.signal();
        } finally {
            lock.unlock();
        }

        try {
            var report = detector.analyze();
            assertTrue(report.hasIssues() && report.toString().contains("while its predicate is satisfied"),
                    "the item is ready but consumer is parked on not-empty (#643). Report:\n" + report);
        } finally {
            consumer.interrupt();
            consumer.join();
        }
    }

    @Test
    @DisplayName("condition variable, predicate registered: an idle consumer parked on an empty queue stays silent (true negative)")
    void conditionVariableWithPredicateStaysSilentOnIdleConsumer() throws InterruptedException {
        ConditionVariableDetector detector = new ConditionVariableDetector();
        ReentrantLock lock = new ReentrantLock();
        java.util.concurrent.locks.Condition notEmpty = lock.newCondition();
        boolean[] ready = {false};
        detector.registerCondition(lock, notEmpty, () -> ready[0], "not-empty");

        Thread consumer = parkedConsumer(detector, lock, notEmpty, ready);
        try {
            var report = detector.analyze();
            assertFalse(report.hasIssues(),
                    "the consumer is parked on an empty queue; predicate is false, so it is an idle "
                            + "consumer, not a stuck waiter (#643). Report:\n" + report);
            assertTrue(report.toString().contains("idle consumer"), report.toString());
        } finally {
            consumer.interrupt();
            consumer.join();
        }
    }

    @Test
    @DisplayName("condition variable, lock registered: an await the body recorded but never parked in stays silent (true negative)")
    void conditionVariableWithItsLockStaysSilentOnARecordedAwaitNobodyParkedIn() throws Exception {
        ConditionVariableDetector detector = new ConditionVariableDetector();
        ReentrantLock lock = new ReentrantLock();
        java.util.concurrent.locks.Condition notEmpty = lock.newCondition();
        detector.registerCondition(lock, notEmpty, "not-empty");

        // The consumer records its await, then finds the item already there and never calls
        // await(): with the condition registered alone this read as a stuck waiter.
        Thread consumer = new Thread(() -> detector.recordAwait(notEmpty, "not-empty"));
        consumer.start();
        consumer.join();

        var report = detector.analyze();
        assertFalse(report.hasIssues(),
                "no thread is parked on the condition; the lock, not the recording, decides a stuck "
                        + "waiter (#592). Report:\n" + report);
    }

    /** A party that returns early on one path; the fixed twin arrives in finally (#602). */
    private static void phaserParty(PhaserDetector detector, java.util.concurrent.Phaser phaser,
                                    boolean earlyReturn, boolean arriveInFinally) {
        try {
            if (earlyReturn) {
                return;
            }
        } finally {
            if (arriveInFinally || !earlyReturn) {
                detector.recordAwaitAdvanceStarted(phaser);
                detector.recordAwaitAdvanceReturned(phaser, phaser.arriveAndAwaitAdvance());
            }
        }
    }

    private static Thread parkedPhaserParty(PhaserDetector detector, java.util.concurrent.Phaser phaser)
            throws InterruptedException {
        Thread waiter = new Thread(() -> phaserParty(detector, phaser, false, false), "waiting-party");
        // arriveAndAwaitAdvance ignores interrupts: a stranded party can only be abandoned.
        waiter.setDaemon(true);
        waiter.start();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (!(phaser.getArrivedParties() == 1 && waiter.getState() == Thread.State.WAITING)) {
            assertTrue(System.nanoTime() < deadline, "the waiting party never parked");
            Thread.sleep(5);
        }
        return waiter;
    }

    @Test
    @DisplayName("phaser: a party's early return strands the other in arriveAndAwaitAdvance (true positive)")
    void phaserFiresWhenAPartyReturnsEarlyWithoutArriving() throws InterruptedException {
        PhaserDetector detector = new PhaserDetector();
        java.util.concurrent.Phaser phase = new java.util.concurrent.Phaser(2);
        detector.registerPhaser(phase, "phase", 2);

        parkedPhaserParty(detector, phase);
        phaserParty(detector, phase, true, false);   // the bug: the early return skips the arrival

        var report = detector.analyze();
        assertTrue(report.hasIssues(),
                "the waiting party never returned and phase 0 still has a party not arrived, with no "
                        + "timed wait recorded (#602). Report:\n" + report);
    }

    @Test
    @DisplayName("phaser: the twin that arrives in finally releases the waiter and stays silent (true negative)")
    void phaserStaysSilentWhenTheEarlyReturnArrivesInFinally() throws InterruptedException {
        PhaserDetector detector = new PhaserDetector();
        java.util.concurrent.Phaser phase = new java.util.concurrent.Phaser(2);
        detector.registerPhaser(phase, "phase", 2);

        Thread waiter = parkedPhaserParty(detector, phase);
        phaserParty(detector, phase, true, true);
        waiter.join(10_000);
        assertFalse(waiter.isAlive(), "both parties arrived, so the phase advanced");

        var report = detector.analyze();
        assertFalse(report.hasIssues(), "every wait returned (#602). Report:\n" + report);
    }

    @Test
    @DisplayName("wakeup: a deadline loop that records its give-up after the last timed wait stays silent (true negative)")
    void wakeupStaysSilentWhenADeadlineLoopGivesUp() throws InterruptedException {
        WakeupDetector detector = new WakeupDetector();
        Object monitor = new Object();
        boolean[] gaveUp = {false};
        Thread consumer = new Thread(() -> {
            synchronized (monitor) {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(20);
                while (true) {   // nobody ever sets the condition
                    long left = deadline - System.nanoTime();
                    if (left <= 0) {
                        detector.recordGaveUp(monitor);
                        gaveUp[0] = true;
                        return;
                    }
                    detector.recordWaitEnter(monitor);
                    try {
                        monitor.wait(Math.max(1, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(left)));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    detector.recordWaitExit(monitor, false);
                }
            }
        });
        consumer.setDaemon(true);
        consumer.start();
        consumer.join(java.util.concurrent.TimeUnit.SECONDS.toMillis(10));
        assertFalse(consumer.isAlive(), "consumer did not finish");

        assertTrue(gaveUp[0], "premise: the loop gave up at its deadline");
        var report = detector.analyzeWakeups();
        assertFalse(report.hasIssues(),
                "the last timed wait ran out and the thread returned without acting on the "
                        + "condition; the recorded give-up closes that return (#607). Report:\n" + report);
    }

    // ---- StatefulLambdaDetector, one writer beside a reader: #770 ----

    /**
     * One task object, run once on each of two threads: the first run mutates the captured
     * counter under the counter's own monitor, the second only reads it. How the reader is
     * recorded, and whether it takes the writer's lock, is what the rows below vary. Before #770
     * only a mutation could be recorded, so the reader reached the detector as an execution with
     * no capture, and one writing thread looked unshared.
     */
    private static Runnable writerBesideReader(StatefulLambdaDetector detector, int[] counter,
                                               boolean readerRecordsTheRead, boolean readerLocks) {
        AtomicBoolean writerTaken = new AtomicBoolean();
        Runnable[] task = new Runnable[1];
        task[0] = () -> {
            detector.recordExecution(task[0], "task", Thread.currentThread());
            if (!writerTaken.getAndSet(true)) {
                synchronized (counter) {
                    counter[0]++;
                    detector.recordCapturedMutation(task[0], "counter", counter, Thread.currentThread());
                }
            } else if (readerLocks) {
                synchronized (counter) {
                    readCapture(detector, task[0], counter, readerRecordsTheRead);
                }
            } else {
                readCapture(detector, task[0], counter, readerRecordsTheRead);
            }
        };
        return task[0];
    }

    private static void readCapture(StatefulLambdaDetector detector, Runnable task, int[] counter,
                                    boolean recordTheRead) {
        if (recordTheRead) {
            detector.recordCapturedRead(task, counter, Thread.currentThread());
        }
        assertTrue(counter[0] >= 0, "the read itself, which is what races the write");
    }

    @Test
    @DisplayName("stateful lambda: a captured read outside the writer's lock fires (true positive)")
    void statefulLambdaFiresWhenAReadRacesTheWriter() throws InterruptedException {
        StatefulLambdaDetector detector = new StatefulLambdaDetector();
        int[] counter = {0};
        Runnable task = writerBesideReader(detector, counter, true, false);
        onTwoThreads(task, task);

        var report = detector.analyze();
        assertTrue(report.hasIssues(),
                "one thread wrote the capture under synchronized (counter) and the other read it "
                        + "holding nothing, so the writer's lock ordered nothing: the reader can "
                        + "see a stale or half-published value");
        assertTrue(report.violations.get(0).contains("counter"), report.violations.toString());
    }

    @Test
    @DisplayName("stateful lambda: the same read under the writer's lock stays silent (true negative)")
    void statefulLambdaStaysSilentWhenTheReadTakesTheWritersLock() throws InterruptedException {
        StatefulLambdaDetector detector = new StatefulLambdaDetector();
        int[] counter = {0};
        Runnable task = writerBesideReader(detector, counter, true, true);
        onTwoThreads(task, task);

        assertFalse(detector.analyze().hasIssues(),
                "the write and the read both held synchronized (counter), the capture's own "
                        + "monitor, which the detector sees without a declaration. Reporting here "
                        + "would be reporting the fix: " + detector.analyze().violations);
    }

    @Test
    @DisplayName("stateful lambda: a reader recorded only as an execution stays silent (pinned false negative)")
    void statefulLambdaMissesAReaderThatRecordsNoRead() throws InterruptedException {
        StatefulLambdaDetector detector = new StatefulLambdaDetector();
        int[] counter = {0};
        Runnable task = writerBesideReader(detector, counter, false, false);
        onTwoThreads(task, task);

        assertFalse(detector.analyze().hasIssues(),
                "PINNED FALSE NEGATIVE: the same unguarded read as the true-positive row, but "
                        + "recordExecution names no capture and probes no lock, so only one thread "
                        + "touched the capture as far as the detector knows. This is the #770 shape; "
                        + "recordCapturedRead is the fix, and the first row is it working. If this "
                        + "fires, executions started counting as reads - update the javadoc of "
                        + "recordCapturedRead and detector-accuracy-eval.md");
    }

    // ---- OptimisticReadValidationDetector, using the values: #762 ----

    /** What the reader does with the values once {@code validate()} has answered. */
    private enum AfterValidate { USE_THE_OPTIMISTIC_VALUES, REREAD_UNDER_THE_READ_LOCK_IF_TORN }

    /**
     * Reads {@code stock} optimistically on one thread while the other takes the write lock,
     * ordered by latches rather than left to chance: with {@code writeInsideTheWindow} the write
     * lands between the read and its {@code validate()}, so the validation fails every run;
     * without it the write finishes before the read starts, so it passes every run. Returns
     * whether the validation passed, for the caller to check its own premise.
     */
    private static boolean optimisticReadBesideAWriter(OptimisticReadValidationDetector detector,
            StampedLock lock, int[] stock, boolean writeInsideTheWindow, AfterValidate then)
            throws InterruptedException {
        CountDownLatch readStarted = new CountDownLatch(1);
        CountDownLatch written = new CountDownLatch(1);
        AtomicBoolean validated = new AtomicBoolean();
        Runnable reader = () -> {
            Thread me = Thread.currentThread();
            if (!writeInsideTheWindow) {
                awaitLatch(written);
            }
            long stamp = lock.tryOptimisticRead();
            detector.recordOptimisticReadStarted(lock, stamp, me);
            int seen = stock[0];
            detector.recordDataAccessed(lock, stamp, me, "stock");
            readStarted.countDown();
            if (writeInsideTheWindow) {
                awaitLatch(written);
            }
            boolean valid = lock.validate(stamp);
            detector.recordValidateCalled(lock, stamp, valid, me);
            validated.set(valid);
            long usedStamp = stamp;
            if (!valid && then == AfterValidate.REREAD_UNDER_THE_READ_LOCK_IF_TORN) {
                usedStamp = lock.readLock();
                try {
                    seen = stock[0];
                } finally {
                    lock.unlockRead(usedStamp);
                }
            }
            detector.recordValuesUsed(lock, usedStamp, me);
            assertTrue(seen >= 0, "the use of the values, which is what the detector judges");
        };
        Runnable writer = () -> {
            if (writeInsideTheWindow) {
                awaitLatch(readStarted);
            }
            long stamp = lock.writeLock();
            try {
                stock[0]++;
            } finally {
                lock.unlockWrite(stamp);
            }
            written.countDown();
        };
        onTwoThreads(reader, writer);
        return validated.get();
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the other thread never reached its step");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("optimistic read: values used after validate() returned false fire (true positive)")
    void optimisticReadFiresWhenTornValuesAreUsed() throws InterruptedException {
        OptimisticReadValidationDetector detector = new OptimisticReadValidationDetector();
        StampedLock lock = new StampedLock();
        boolean validated = optimisticReadBesideAWriter(detector, lock, new int[] {100}, true,
                AfterValidate.USE_THE_OPTIMISTIC_VALUES);

        assertFalse(validated, "premise: the write landed inside the read's window");
        var report = detector.analyze();
        assertTrue(report.hasIssues(),
                "validate() said the snapshot may be torn and the reader used it anyway, with no "
                        + "re-read and no retry: that use is the defect, not the failed validation");
        assertTrue(report.violations.get(0).contains("used after validate() returned false"),
                report.violations.toString());
    }

    @Test
    @DisplayName("optimistic read: the same torn read, re-read under readLock() before use, stays silent (true negative)")
    void optimisticReadStaysSilentWhenTheTornValuesAreReread() throws InterruptedException {
        OptimisticReadValidationDetector detector = new OptimisticReadValidationDetector();
        StampedLock lock = new StampedLock();
        boolean validated = optimisticReadBesideAWriter(detector, lock, new int[] {100}, true,
                AfterValidate.REREAD_UNDER_THE_READ_LOCK_IF_TORN);

        assertFalse(validated, "premise: the write landed inside the read's window");
        assertFalse(detector.analyze().hasIssues(),
                "the same failed validation as the row above, followed by the documented "
                        + "fallback: the values used are the ones re-read under the read-lock "
                        + "stamp. Until #762 the failed validation itself was the finding, so "
                        + "this idiom fired whenever a writer intervened: "
                        + detector.analyze().violations);
    }

    @Test
    @DisplayName("optimistic read: values used after validate() returned true stay silent (true negative)")
    void optimisticReadStaysSilentWhenTheValidationPassed() throws InterruptedException {
        OptimisticReadValidationDetector detector = new OptimisticReadValidationDetector();
        StampedLock lock = new StampedLock();
        boolean validated = optimisticReadBesideAWriter(detector, lock, new int[] {100}, false,
                AfterValidate.USE_THE_OPTIMISTIC_VALUES);

        assertTrue(validated, "premise: the write finished before the optimistic read began");
        assertFalse(detector.analyze().hasIssues(),
                "the same use of the optimistic values, after a validate() that passed: nothing "
                        + "wrote between the read and the check, so the snapshot is consistent: "
                        + detector.analyze().violations);
    }
    // ---- ConcurrentCloseRaceDetector (#2162) ----

    /**
     * A handle that frees something on close, guarded the way the findings in #2162 were: by a
     * plain {@code boolean} both closers can read as {@code false}, or by the fix, a
     * compare-and-set only one closer wins. Both record the teardown where it actually runs. The
     * latch holds each closer just past its check until the other has made its own, so the two
     * checks always interleave: the plain flag lets both through, the gate lets one through.
     */
    private static final class ClosableHandle {
        private final ConcurrentCloseRaceDetector detector;
        private final boolean gated;
        private final AtomicBoolean gate = new AtomicBoolean();
        private boolean closed;
        private final AtomicInteger frees = new AtomicInteger();
        private final CountDownLatch bothChecked = new CountDownLatch(2);

        ClosableHandle(ConcurrentCloseRaceDetector detector, boolean gated) {
            this.detector = detector;
            this.gated = gated;
        }

        void close() {
            boolean won;
            if (gated) {
                won = gate.compareAndSet(false, true);
            } else {
                won = !closed;
            }
            bothChecked.countDown();
            if (!won) {
                return;
            }
            awaitQuietly(bothChecked, 1_000);
            detector.recordCloseStart(this);
            frees.incrementAndGet();
            closed = true;
            detector.recordCloseEnd(this);
        }
    }

    private static void awaitQuietly(CountDownLatch latch, long millis) {
        try {
            latch.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    @DisplayName("close race: two closers past a plain closed flag both tear down (true positive)")
    void closeRaceFiresOnAnUnguardedDoubleTeardown() throws InterruptedException {
        ConcurrentCloseRaceDetector detector = new ConcurrentCloseRaceDetector();
        ClosableHandle handle = new ClosableHandle(detector, false);
        onTwoThreads(handle::close, handle::close);

        assertEquals(2, handle.frees.get(), "premise: both closers passed the plain flag and freed");
        // Overlapping teardowns are concurrentClose, one finished before the other began is
        // doubleClose; the scheduler decides which, and both are the double free.
        assertTrue(detector.analyze().structuredViolations.stream()
                        .anyMatch(v -> "concurrentClose".equals(v.attributes().get("issue"))
                                || "doubleClose".equals(v.attributes().get("issue"))),
                "two threads both ran the teardown, which is the native double free of "
                        + "LmdbJava's Env.close() (#1991): " + detector.analyze());
    }

    @Test
    @DisplayName("close race: the same two closers behind a compare-and-set gate stay silent (true negative)")
    void closeRaceStaysSilentBehindACompareAndSetGate() throws InterruptedException {
        ConcurrentCloseRaceDetector detector = new ConcurrentCloseRaceDetector();
        ClosableHandle handle = new ClosableHandle(detector, true);
        onTwoThreads(handle::close, handle::close);

        assertEquals(1, handle.frees.get(), "premise: exactly one closer won the gate");
        assertFalse(detector.analyze().hasIssues(),
                "the loser of the gate returns without tearing down, so nothing overlaps: "
                        + detector.analyze());
    }

    /**
     * A reader and a closer on one resource. The reader holds its operation open until the
     * closer has started (or 200 ms pass); the closer waits for the read to be in flight before
     * it starts. Unguarded, the close lands inside the read. With a read-write lock, the read
     * holds the read lock and the close waits for the write lock, so the read times out its wait
     * and ends first.
     */
    private static void readBesideAClose(ConcurrentCloseRaceDetector detector, boolean locked)
            throws InterruptedException {
        Object resource = new Object();
        java.util.concurrent.locks.ReadWriteLock lock = new java.util.concurrent.locks.ReentrantReadWriteLock();
        CountDownLatch readInFlight = new CountDownLatch(1);
        CountDownLatch closeStarted = new CountDownLatch(1);
        onTwoThreads(
                () -> {
                    if (locked) {
                        lock.readLock().lock();
                    }
                    try {
                        detector.recordOperationStart(resource, "read");
                        readInFlight.countDown();
                        awaitQuietly(closeStarted, 200);
                        detector.recordOperationEnd(resource);
                    } finally {
                        if (locked) {
                            lock.readLock().unlock();
                        }
                    }
                },
                () -> {
                    awaitQuietly(readInFlight, 1_000);
                    if (locked) {
                        lock.writeLock().lock();
                    }
                    try {
                        detector.recordCloseStart(resource);
                        closeStarted.countDown();
                        detector.recordCloseEnd(resource);
                    } finally {
                        if (locked) {
                            lock.writeLock().unlock();
                        }
                    }
                });
    }

    @Test
    @DisplayName("close race: a close that lands inside another thread's read fires (true positive)")
    void closeRaceFiresOnACloseDuringARead() throws InterruptedException {
        ConcurrentCloseRaceDetector detector = new ConcurrentCloseRaceDetector();
        readBesideAClose(detector, false);
        assertTrue(detector.analyze().structuredViolations.stream()
                        .anyMatch(v -> "useDuringClose".equals(v.attributes().get("issue"))),
                "the close started while the read was in flight, the shape of CXF's "
                        + "contentLength() racing close() (#1995): " + detector.analyze());
    }

    @Test
    @DisplayName("close race: the same read and close under a read-write lock stay silent (true negative)")
    void closeRaceStaysSilentUnderAReadWriteLock() throws InterruptedException {
        ConcurrentCloseRaceDetector detector = new ConcurrentCloseRaceDetector();
        readBesideAClose(detector, true);
        assertFalse(detector.analyze().hasIssues(),
                "the close waits for the write lock until the read has ended: " + detector.analyze());
    }
    // ---- PooledObjectUseAfterReturnDetector (#2163) ----

    /**
     * A last-in-first-out pool, as most connection pools are, with the release a caller can call
     * twice: once in a {@code finally} and once on an error path. The unguarded pool accepts both,
     * so the object sits on top of the idle stack twice and the next two borrowers both get it; the guarded pool keeps the set of objects it
     * has lent and ignores a release of one it does not. Both record a return only once accepted.
     */
    private static final class QueuePool {
        private final PooledObjectUseAfterReturnDetector detector;
        private final boolean refusesUnlent;
        private final java.util.Deque<Object> idle = new java.util.concurrent.ConcurrentLinkedDeque<>();
        private final java.util.Set<Object> lent = ConcurrentHashMap.newKeySet();

        QueuePool(PooledObjectUseAfterReturnDetector detector, boolean refusesUnlent, Object... objects) {
            this.detector = detector;
            this.refusesUnlent = refusesUnlent;
            idle.addAll(List.of(objects));
        }

        Object borrow() {
            Object o = idle.pollFirst();
            if (o == null) {
                throw new IllegalStateException("pool exhausted");
            }
            lent.add(o);
            detector.recordBorrowed(this, o);
            return o;
        }

        void release(Object o) {
            if (!lent.remove(o) && refusesUnlent) {
                return;
            }
            detector.recordReturned(this, o);   // before the next borrower can take it
            idle.addFirst(o);
        }
    }

    /**
     * One caller releases its connection twice; then two threads collide on a barrier and each
     * borrows. Unguarded, the idle stack holds the one connection twice on top, so both borrowers
     * get it.
     */
    private static Object[] doubleReleaseThenTwoBorrowers(QueuePool pool) throws InterruptedException {
        Object c = pool.borrow();
        pool.release(c);                   // the finally
        pool.release(c);                   // the error path, again
        Object[] got = new Object[2];
        onTwoThreads(() -> got[0] = pool.borrow(), () -> got[1] = pool.borrow());
        return got;
    }

    @Test
    @DisplayName("pooled object: a double release lends one object to two borrowers (true positive)")
    void pooledObjectFiresOnADoubleReleaseAndTheDualLeaseItCauses() throws InterruptedException {
        PooledObjectUseAfterReturnDetector detector = new PooledObjectUseAfterReturnDetector();
        Object[] got = doubleReleaseThenTwoBorrowers(
                new QueuePool(detector, false, new Object(), new Object()));

        assertTrue(got[0] == got[1], "premise: both borrowers were handed the one connection");
        List<Object> issues = detector.analyze().structuredViolations.stream()
                .map(v -> v.attributes().get("issue")).toList();
        assertTrue(issues.contains("doubleReturn") && issues.contains("dualActiveLease"),
                "the second release put the connection in the idle queue twice, and the next two "
                        + "borrowers both took it: " + detector.analyze());
    }

    @Test
    @DisplayName("pooled object: the same double release refused by the pool stays silent (true negative)")
    void pooledObjectStaysSilentWhenThePoolRefusesAnUnlentRelease() throws InterruptedException {
        PooledObjectUseAfterReturnDetector detector = new PooledObjectUseAfterReturnDetector();
        Object[] got = doubleReleaseThenTwoBorrowers(
                new QueuePool(detector, true, new Object(), new Object()));

        assertTrue(got[0] != got[1], "premise: each borrower got its own connection");
        assertFalse(detector.analyze().hasIssues(),
                "the pool ignored the second release, so nothing was lent twice: " + detector.analyze());
    }
    // ---- AlienCallUnderLockDetector (#2165) ----

    /**
     * A notifier that calls its listeners. The closed-call version does it inside its own monitor;
     * the open-call version copies the listener list under the monitor and calls them after
     * releasing it. The listener writes to an audit log guarded by the log's own lock. Both carry
     * the same probes, so the detector's only evidence of the difference is whether the notifier's
     * monitor is held when the listener runs.
     */
    private static final class Notifier {
        private final AlienCallUnderLockDetector detector;
        private final boolean openCall;
        private final List<Runnable> listeners = new java.util.ArrayList<>();

        Notifier(AlienCallUnderLockDetector detector, boolean openCall) {
            this.detector = detector;
            this.openCall = openCall;
        }

        synchronized void subscribe(Runnable listener) {
            listeners.add(listener);
        }

        void publish() {
            List<Runnable> snapshot;
            synchronized (this) {
                if (!openCall) {
                    listeners.forEach(this::call);
                    return;
                }
                snapshot = List.copyOf(listeners);
            }
            snapshot.forEach(this::call);
        }

        private void call(Runnable listener) {
            detector.enterCallback(this, "audit listener");
            try {
                listener.run();
            } finally {
                detector.exitCallback();
            }
        }
    }

    private static void publishFromTwoThreads(AlienCallUnderLockDetector detector, boolean openCall)
            throws InterruptedException {
        Notifier notifier = new Notifier(detector, openCall);
        Object auditLog = new Object();
        AtomicInteger written = new AtomicInteger();
        notifier.subscribe(() -> {
            synchronized (auditLog) {
                detector.recordLockAcquired(auditLog);
                written.incrementAndGet();
            }
        });
        onTwoThreads(notifier::publish, notifier::publish);
        assertEquals(2, written.get(), "premise: both publishes reached the listener");
    }

    @Test
    @DisplayName("alien call under lock: a listener taking its own lock inside the notifier's monitor (true positive)")
    void alienCallFiresWhenTheListenerRunsInsideTheNotifiersMonitor() throws InterruptedException {
        AlienCallUnderLockDetector detector = new AlienCallUnderLockDetector();
        publishFromTwoThreads(detector, false);

        var report = detector.analyze();
        assertTrue(report.structuredViolations.stream()
                        .anyMatch(v -> "externalLock".equals(v.attributes().get("issue"))),
                "the listener took the audit log's lock while the notifier held its own: " + report);
    }

    @Test
    @DisplayName("alien call under lock: the same listener called after the monitor is released stays silent (true negative)")
    void alienCallStaysSilentForAnOpenCall() throws InterruptedException {
        AlienCallUnderLockDetector detector = new AlienCallUnderLockDetector();
        publishFromTwoThreads(detector, true);

        assertFalse(detector.analyze().hasIssues(),
                "the listener ran after the notifier released its monitor: " + detector.analyze());
    }
    // ---- BlockingIoUnderLockDetector (#2170) ----

    /**
     * A file-backed cache. The convoy version reads the file inside its own monitor, so every
     * lookup waits behind whichever thread is on the disk; the fixed version reads outside it and
     * publishes with {@code putIfAbsent}. Both make the same real read through the same probe.
     */
    private static final class FileCache {
        private final BlockingIoUnderLockDetector detector;
        private final boolean readOutsideTheLock;
        private final java.nio.file.Path file;
        private final java.util.Map<String, String> entries = new java.util.HashMap<>();

        FileCache(BlockingIoUnderLockDetector detector, boolean readOutsideTheLock, java.nio.file.Path file) {
            this.detector = detector;
            this.readOutsideTheLock = readOutsideTheLock;
            this.file = file;
        }

        String get(String key) {
            if (readOutsideTheLock) {
                synchronized (this) {
                    String hit = entries.get(key);
                    if (hit != null) {
                        return hit;
                    }
                }
                String loaded = read();
                synchronized (this) {
                    String raced = entries.putIfAbsent(key, loaded);
                    return raced == null ? loaded : raced;
                }
            }
            synchronized (this) {
                try (var held = HeldLocks.holding(this)) {
                    return entries.computeIfAbsent(key, k -> read());
                }
            }
        }

        private String read() {
            detector.recordBlockingIo(file, "Files.readString");
            try {
                return java.nio.file.Files.readString(file);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
    }

    private static void twoThreadsLoadTwoKeys(BlockingIoUnderLockDetector detector, boolean readOutsideTheLock)
            throws Exception {
        java.nio.file.Path file = java.nio.file.Files.createTempFile("blocking-io-under-lock", ".txt");
        try {
            java.nio.file.Files.writeString(file, "value");
            FileCache cache = new FileCache(detector, readOutsideTheLock, file);
            onTwoThreads(() -> cache.get("a"), () -> cache.get("b"));
        } finally {
            java.nio.file.Files.deleteIfExists(file);
        }
    }

    @Test
    @DisplayName("blocking I/O under lock: two threads read a file inside the cache's monitor (true positive)")
    void blockingIoFiresWhenTwoThreadsReadInsideTheCacheMonitor() throws Exception {
        BlockingIoUnderLockDetector detector = new BlockingIoUnderLockDetector();
        twoThreadsLoadTwoKeys(detector, false);

        var report = detector.analyze();
        assertTrue(report.structuredViolations.stream()
                        .anyMatch(v -> "ioUnderSharedLock".equals(v.attributes().get("issue"))
                                && v.severity() == IssueSeverity.HIGH),
                "both loads read the file while holding the cache's monitor: " + report);
    }

    @Test
    @DisplayName("blocking I/O under lock: the same reads made outside the monitor stay silent (true negative)")
    void blockingIoStaysSilentWhenTheReadIsOutsideTheMonitor() throws Exception {
        BlockingIoUnderLockDetector detector = new BlockingIoUnderLockDetector();
        twoThreadsLoadTwoKeys(detector, true);

        assertFalse(detector.analyze().hasIssues(),
                "the file was read with no lock held: " + detector.analyze());
    }
    // ---- DeadlineOutlivedMutationDetector (#2169) ----

    /**
     * A charge with a two-step retry: the first attempt is bounded by {@code orTimeout}; when it
     * times out the caller charges again. The first attempt is held until after the timeout, then
     * finishes. The zombie version writes the ledger anyway, so the charge lands twice; the
     * cooperative version checks its bounded future and stops. Both carry the same probes.
     */
    private static int chargeWithRetry(DeadlineOutlivedMutationDetector detector, boolean cooperative)
            throws InterruptedException {
        java.util.Queue<String> ledger = new java.util.concurrent.ConcurrentLinkedQueue<>();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch firstDone = new CountDownLatch(1);
        Object first = new Object();
        java.util.concurrent.atomic.AtomicReference<CompletableFuture<String>> boundedRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        // Its own thread, not the common pool: other evals running beside this one can hold every
        // common-pool worker, and the attempt then never starts (seen once, 2026-12-15).
        java.util.concurrent.ExecutorService attemptThread = java.util.concurrent.Executors.newSingleThreadExecutor();
        CompletableFuture<String> work = CompletableFuture.supplyAsync(() -> {
            started.countDown();
            try {
                release.await();
                CompletableFuture<String> bounded = boundedRef.get();
                if (!cooperative || bounded == null || !bounded.isDone()) {
                    detector.recordMutation(first, "ledger");
                    ledger.add("charge-1");
                }
                return "receipt-1";
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } finally {
                firstDone.countDown();
            }
        }, attemptThread);
        // The deadline goes on once the attempt runs: a future that times out before its task starts
        // never runs the task.
        assertTrue(started.await(10, TimeUnit.SECONDS), "premise: the first attempt started");
        CompletableFuture<String> bounded = detector.watch(work.orTimeout(20, TimeUnit.MILLISECONDS), first);
        boundedRef.set(bounded);
        try {
            bounded.join();
        } catch (java.util.concurrent.CompletionException timedOut) {
            Object retry = new Object();
            detector.watch(CompletableFuture.completedFuture("receipt-2"), retry);
            detector.recordMutation(retry, "ledger");
            ledger.add("charge-2");
        }
        release.countDown();
        try {
            assertTrue(firstDone.await(10, TimeUnit.SECONDS), "premise: the first attempt finished");
        } finally {
            attemptThread.shutdownNow();
        }
        return ledger.size();
    }

    @Test
    @DisplayName("deadline outlived: a timed-out charge that still writes the ledger beside its retry (true positive)")
    void deadlineOutlivedFiresWhenTheTimedOutAttemptStillWrites() throws InterruptedException {
        DeadlineOutlivedMutationDetector detector = new DeadlineOutlivedMutationDetector();
        int charges = chargeWithRetry(detector, false);

        assertEquals(2, charges, "premise: the retry and the zombie attempt both charged");
        var report = detector.analyze();
        assertTrue(report.structuredViolations.stream()
                        .anyMatch(v -> "ledger".equals(v.attributes().get("target"))
                                && Integer.valueOf(1).equals(v.attributes().get("attempts"))),
                "the first attempt wrote the ledger after orTimeout gave up on it: " + report);
    }

    @Test
    @DisplayName("deadline outlived: the same attempt that checks its deadline before writing stays silent (true negative)")
    void deadlineOutlivedStaysSilentWhenTheAttemptStopsAtItsDeadline() throws InterruptedException {
        DeadlineOutlivedMutationDetector detector = new DeadlineOutlivedMutationDetector();
        int charges = chargeWithRetry(detector, true);

        assertEquals(1, charges, "premise: only the retry charged");
        assertFalse(detector.analyze().hasIssues(),
                "the first attempt saw its deadline and wrote nothing: " + detector.analyze());
    }
    // ---- AsyncContextPropagationLossDetector (#2175) ----

    /**
     * Two request threads, each with its own tenant in a ThreadLocal, hand an audit task to one
     * shared pool. The plain executor runs the task with whatever the pool thread has (nothing);
     * the propagating wrapper captures the tenant at submission and restores it around the task,
     * as a context-propagating executor does. Both carry the same probes.
     */
    private static void twoRequestsAuditOnASharedPool(AsyncContextPropagationLossDetector detector,
                                                      boolean propagate) throws Exception {
        ThreadLocal<String> tenant = new ThreadLocal<>();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.function.Function<String, Runnable> request = name -> () -> {
                tenant.set(name);
                try {
                    Object handOff = new Object();
                    detector.recordThreadLocalHandOff(handOff, "tenant", tenant);
                    String captured = tenant.get();
                    Runnable audit = () -> detector.recordThreadLocalRead(handOff, "tenant", tenant);
                    Runnable submitted = !propagate ? audit : () -> {
                        tenant.set(captured);
                        try {
                            audit.run();
                        } finally {
                            tenant.remove();
                        }
                    };
                    pool.submit(submitted).get(10, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                } finally {
                    tenant.remove();
                }
            };
            onTwoThreads(request.apply("acme"), request.apply("globex"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("async context: an audit task on a shared pool finds its submitter's tenant missing (true positive)")
    void asyncContextFiresWhenThePoolThreadHasNoTenant() throws Exception {
        AsyncContextPropagationLossDetector detector = new AsyncContextPropagationLossDetector();
        twoRequestsAuditOnASharedPool(detector, false);

        var report = detector.analyze();
        assertTrue(report.structuredViolations.stream()
                        .anyMatch(v -> "contextLost".equals(v.attributes().get("issue"))
                                && Integer.valueOf(2).equals(v.attributes().get("tasks"))),
                "both audit tasks ran on pool threads with no tenant bound: " + report);
    }

    @Test
    @DisplayName("async context: the same tasks through a propagating wrapper stay silent (true negative)")
    void asyncContextStaysSilentThroughAPropagatingWrapper() throws Exception {
        AsyncContextPropagationLossDetector detector = new AsyncContextPropagationLossDetector();
        twoRequestsAuditOnASharedPool(detector, true);

        assertFalse(detector.analyze().hasIssues(),
                "the wrapper restored each submitter's tenant around its task: " + detector.analyze());
    }
    // ---- NioFileLockConcurrencyDetector (#2167) ----

    /**
     * Two threads append to one journal file, each through its own channel, taking a FileLock on
     * the whole file around the write. Unguarded, the second lock throws
     * OverlappingFileLockException whenever the holds meet, and the code is wrong whether or not
     * they meet this time; guarded, one JVM lock serializes the span from lock() to release().
     */
    private static int twoAppendersOnOneJournal(NioFileLockConcurrencyDetector detector, boolean guarded)
            throws Exception {
        java.nio.file.Path journal = java.nio.file.Files.createTempFile("journal", ".bin");
        java.util.concurrent.locks.ReentrantLock jvmLock = new java.util.concurrent.locks.ReentrantLock();
        AtomicInteger overlapped = new AtomicInteger();
        Runnable append = () -> {
            if (guarded) {
                jvmLock.lock();
            }
            try (var held = guarded ? HeldLocks.holding(jvmLock) : HeldLocks.holding(null);
                 java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(journal,
                         java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.APPEND)) {
                detector.recordLockAttempt(journal, 0, Long.MAX_VALUE);
                java.nio.channels.FileLock lock = ch.lock();
                detector.recordLockAcquired(journal, lock);
                try {
                    ch.write(java.nio.ByteBuffer.wrap(new byte[] {1}));
                } finally {
                    lock.release();
                }
            } catch (java.nio.channels.OverlappingFileLockException e) {
                overlapped.incrementAndGet();
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            } finally {
                if (guarded) {
                    jvmLock.unlock();
                }
            }
        };
        try {
            onTwoThreads(append, append);
        } finally {
            java.nio.file.Files.deleteIfExists(journal);
        }
        return overlapped.get();
    }

    @Test
    @DisplayName("file lock: two appenders lock one journal with nothing in the JVM between them (true positive)")
    void fileLockFiresWhenTwoThreadsLockOneFileUnserialized() throws Exception {
        NioFileLockConcurrencyDetector detector = new NioFileLockConcurrencyDetector();
        int overlapped = twoAppendersOnOneJournal(detector, false);

        var report = detector.analyze();
        assertTrue(report.structuredViolations.stream()
                        .anyMatch(v -> "unserializedFileLock".equals(v.attributes().get("issue"))),
                "both threads locked the whole journal holding no JVM lock in common ("
                        + overlapped + " OverlappingFileLockException this time): " + report);
    }

    @Test
    @DisplayName("file lock: the same appenders serialized by one JVM lock stay silent (true negative)")
    void fileLockStaysSilentWhenAJvmLockSerializesTheSpan() throws Exception {
        NioFileLockConcurrencyDetector detector = new NioFileLockConcurrencyDetector();
        int overlapped = twoAppendersOnOneJournal(detector, true);

        assertEquals(0, overlapped, "premise: the JVM lock kept the holds apart");
        assertFalse(detector.analyze().hasIssues(),
                "one ReentrantLock serialized each lock-to-release span: " + detector.analyze());
    }
    // ---- NioSelectorConcurrencyDetector (#2166) ----

    /**
     * An event loop selects on a real selector and drains its selected keys, while a stats thread
     * counts the selected keys. Off the loop, the count iterates a set the selection is changing;
     * routed through the loop's task queue, only the loop thread ever touches the key set.
     */
    private static int loopWithAStatsReader(NioSelectorConcurrencyDetector detector, boolean offLoop)
            throws Exception {
        AtomicInteger modified = new AtomicInteger();
        java.util.Queue<Runnable> tasks = new java.util.concurrent.ConcurrentLinkedQueue<>();
        java.nio.channels.Pipe pipe = java.nio.channels.Pipe.open();
        try (java.nio.channels.Selector selector = java.nio.channels.Selector.open()) {
            pipe.source().configureBlocking(false);
            pipe.source().register(selector, java.nio.channels.SelectionKey.OP_READ);
            pipe.sink().write(java.nio.ByteBuffer.wrap(new byte[] {1}));       // always readable
            Runnable loop = () -> {
                for (int pass = 0; pass < 200; pass++) {
                    try {
                        detector.recordSelect(selector);
                        selector.selectNow();
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                    for (Runnable task; (task = tasks.poll()) != null; ) {
                        task.run();
                    }
                    detector.recordKeySetAccess(selector);
                    selector.selectedKeys().clear();
                }
            };
            Runnable stats = () -> {
                for (int i = 0; i < 50; i++) {
                    if (offLoop) {
                        detector.recordKeySetAccess(selector);
                        try {
                            for (var key : selector.selectedKeys()) {
                                key.isValid();
                            }
                        } catch (java.util.ConcurrentModificationException e) {
                            modified.incrementAndGet();
                        }
                    } else {
                        tasks.add(() -> {
                            detector.recordKeySetAccess(selector);
                            selector.selectedKeys().size();
                        });
                    }
                }
            };
            onTwoThreads(loop, stats);
        } finally {
            pipe.source().close();
            pipe.sink().close();
        }
        return modified.get();
    }

    @Test
    @DisplayName("selector: a stats thread iterates the selected keys while the loop selects (true positive)")
    void selectorFiresWhenTheKeySetIsReadOffTheLoop() throws Exception {
        NioSelectorConcurrencyDetector detector = new NioSelectorConcurrencyDetector();
        int modified = loopWithAStatsReader(detector, true);

        var report = detector.analyze();
        assertTrue(report.structuredViolations.stream()
                        .anyMatch(v -> "keySetRace".equals(v.attributes().get("issue"))),
                "the stats thread used the key set the loop was selecting into ("
                        + modified + " ConcurrentModificationException this time): " + report);
    }

    @Test
    @DisplayName("selector: the same count run as a task on the loop stays silent (true negative)")
    void selectorStaysSilentWhenTheLoopOwnsTheKeySet() throws Exception {
        NioSelectorConcurrencyDetector detector = new NioSelectorConcurrencyDetector();
        int modified = loopWithAStatsReader(detector, false);

        assertEquals(0, modified, "premise: nothing iterated the key set off the loop");
        assertFalse(detector.analyze().hasIssues(),
                "only the loop thread touched the key set: " + detector.analyze());
    }
    // ---- NioAsyncChannelConcurrencyDetector (#2173) ----

    /**
     * A writer sends a 4 MB message over a real loopback socket whose peer is slow to read, so the
     * write is still pending, then reuses the buffer for its next message. Reused at once, the
     * proactor is still sending from it; reused after the write's Future completes, it is free.
     */
    private static boolean writerReusingItsBuffer(NioAsyncChannelConcurrencyDetector detector,
            boolean waitForCompletion) throws Exception {
        try (var server = java.nio.channels.AsynchronousServerSocketChannel.open()
                     .bind(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0));
             var client = java.nio.channels.AsynchronousSocketChannel.open()) {
            client.connect(server.getLocalAddress()).get(5, TimeUnit.SECONDS);
            try (var peer = server.accept().get(5, TimeUnit.SECONDS)) {
                java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(4 << 20);
                java.util.concurrent.Future<Integer> pending = null;
                for (int i = 0; i < 200 && pending == null; i++) {   // fill the socket buffers first
                    buf.clear();
                    detector.recordWrite(client, buf);
                    var f = client.write(buf);
                    try {
                        f.get(200, TimeUnit.MILLISECONDS);
                        detector.recordCompleted(client, buf);
                    } catch (java.util.concurrent.TimeoutException stillPending) {
                        pending = f;
                    }
                }
                assertTrue(pending != null, "premise: the peer is not reading yet, so a write stays pending");
                Thread drain = new Thread(() -> {
                    java.nio.ByteBuffer sink = java.nio.ByteBuffer.allocate(1 << 20);
                    try {
                        while (peer.read(sink).get(5, TimeUnit.SECONDS) > 0) {
                            sink.clear();
                        }
                    } catch (Exception closed) {
                        // the test closed the link
                    }
                });
                if (waitForCompletion) {
                    drain.start();
                    pending.get(10, TimeUnit.SECONDS);
                    detector.recordCompleted(client, buf);
                }
                detector.recordBufferAccess(buf);          // the next message goes into buf
                buf.clear();
                boolean stillPending = !pending.isDone();
                client.close();
                if (!waitForCompletion) {
                    drain.start();
                }
                drain.join(10_000);
                return stillPending;
            }
        }
    }

    @Test
    @DisplayName("async channel: a writer reuses its buffer while the 4 MB write is pending (true positive)")
    void asyncChannelFiresWhenABufferIsReusedInFlight() throws Exception {
        NioAsyncChannelConcurrencyDetector detector = new NioAsyncChannelConcurrencyDetector();
        boolean stillPending = writerReusingItsBuffer(detector, false);

        assertTrue(stillPending, "premise: the write had not completed when the buffer was cleared");
        var report = detector.analyze();
        assertTrue(report.structuredViolations.stream()
                        .anyMatch(v -> "bufferInFlight".equals(v.attributes().get("issue"))),
                "the buffer was cleared under a pending write: " + report);
    }

    @Test
    @DisplayName("async channel: the same writer waiting for the write's completion stays silent (true negative)")
    void asyncChannelStaysSilentWhenTheBufferIsReusedAfterCompletion() throws Exception {
        NioAsyncChannelConcurrencyDetector detector = new NioAsyncChannelConcurrencyDetector();
        boolean stillPending = writerReusingItsBuffer(detector, true);

        assertFalse(stillPending, "premise: the write completed before the buffer was reused");
        assertFalse(detector.analyze().hasIssues(),
                "the buffer was reused only after its write completed: " + detector.analyze());
    }
    // ---- MappedByteBufferLifecycleRaceDetector (#2174) ----

    /**
     * A log segment is a real mapping of a real file; a reader reads a slice of it while a closer
     * unmaps it. Guarded by a volatile closed flag, the reader checks the flag, the closer flips it
     * and unmaps, and the reader then reads an unmapped address (forced here with latches). Guarded
     * by a read-write lock, the closer waits for the reader. The cleaner is recorded, not run, so the
     * buggy read does not crash the test JVM.
     */
    private static boolean readerRacingAnUnmap(MappedByteBufferLifecycleRaceDetector detector, boolean rwLock)
            throws Exception {
        java.nio.file.Path file = java.nio.file.Files.createTempFile("segment", ".log");
        file.toFile().deleteOnExit();
        java.util.concurrent.locks.ReentrantReadWriteLock lock = new java.util.concurrent.locks.ReentrantReadWriteLock();
        java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
        CountDownLatch readerChecked = new CountDownLatch(1);
        CountDownLatch closerDone = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean closerFinishedFirst = new java.util.concurrent.atomic.AtomicBoolean();
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(file,
                java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE)) {
            java.nio.MappedByteBuffer segment = ch.map(java.nio.channels.FileChannel.MapMode.READ_WRITE, 0, 4096);
            detector.recordMapped(file, segment, 0);
            java.nio.ByteBuffer slice = segment.slice(0, 512);
            detector.recordView(segment, slice, 0);
            Runnable reader = () -> {
                if (rwLock) {
                    lock.readLock().lock();
                }
                try {
                    if (!closed.get()) {
                        readerChecked.countDown();
                        closerFinishedFirst.set(closerDone.await(200, TimeUnit.MILLISECONDS));
                        detector.recordAccess(slice);
                        slice.get(0);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    if (rwLock) {
                        lock.readLock().unlock();
                    }
                }
            };
            Runnable closer = () -> {
                try {
                    readerChecked.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (rwLock) {
                    lock.writeLock().lock();
                }
                try {
                    closed.set(true);
                    detector.recordUnmap(segment);        // Unsafe.invokeCleaner(segment)
                } finally {
                    if (rwLock) {
                        lock.writeLock().unlock();
                    }
                }
                closerDone.countDown();
            };
            onTwoThreads(reader, closer);
        }
        return closerFinishedFirst.get();
    }

    @Test
    @DisplayName("mapped buffer: a reader passes a closed-flag check, then reads after the unmap (true positive)")
    void mappedBufferFiresWhenASliceIsReadAfterTheUnmap() throws Exception {
        MappedByteBufferLifecycleRaceDetector detector = new MappedByteBufferLifecycleRaceDetector();
        boolean closerFirst = readerRacingAnUnmap(detector, false);

        assertTrue(closerFirst, "premise: the closer unmapped between the reader's check and its read");
        var report = detector.analyze();
        assertTrue(report.structuredViolations.stream()
                        .anyMatch(v -> "useAfterUnmap".equals(v.attributes().get("issue"))),
                "the slice was read after its mapping was unmapped: " + report);
    }

    @Test
    @DisplayName("mapped buffer: the same reader and closer under a read-write lock stay silent (true negative)")
    void mappedBufferStaysSilentWhenTheCloserWaitsForTheReader() throws Exception {
        MappedByteBufferLifecycleRaceDetector detector = new MappedByteBufferLifecycleRaceDetector();
        boolean closerFirst = readerRacingAnUnmap(detector, true);

        assertFalse(closerFirst, "premise: the write lock held the closer until the read finished");
        assertFalse(detector.analyze().hasIssues(),
                "the unmap came after the read: " + detector.analyze());
    }

    // ---- CoroutineCancellationSwallowingDetector (#2164) ----

    /**
     * A poll loop on its own thread, shaped like a coroutine's: {@code job} is its Job, and the
     * suspension point at the top of each turn throws {@code CancellationException} once the job is
     * cancelled, as kotlinx's {@code delay} does. The buggy loop catches {@code Exception}, logs and
     * goes round again; the fixed one rethrows the cancellation first. The main thread cancels the
     * job after the loop's first turn and counts the turns that went on past a caught cancellation.
     */
    private static int turnsAfterCancel(CoroutineCancellationSwallowingDetector detector, boolean rethrow)
            throws InterruptedException {
        CompletableFuture<Void> job = new CompletableFuture<>();
        CountDownLatch firstTurn = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger zombieTurns = new java.util.concurrent.atomic.AtomicInteger();
        Thread loop = new Thread(() -> {
            for (int turn = 0; turn < 20; turn++) {
                boolean caughtCancellation = false;
                try {
                    if (job.isCancelled()) {
                        throw new java.util.concurrent.CancellationException("Job was cancelled"); // delay()
                    }
                    firstTurn.countDown();
                    Thread.sleep(2);                                                          // poll()
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (RuntimeException e) {
                    detector.recordCaught(job, e);
                    caughtCancellation = e instanceof java.util.concurrent.CancellationException;
                    if (rethrow && e instanceof java.util.concurrent.CancellationException) {
                        detector.recordRethrown(job);
                        return;                                                               // throw e
                    }
                }
                if (caughtCancellation) {
                    zombieTurns.incrementAndGet();                                            // went on
                }
                detector.recordContinued(job, "poll loop");
            }
        }, "poll-loop");
        loop.start();
        assertTrue(firstTurn.await(10, TimeUnit.SECONDS), "premise: the loop started");
        job.cancel(false);
        loop.join(10_000);
        return zombieTurns.get();
    }

    @Test
    @DisplayName("coroutine cancellation: a poll loop that catches Exception keeps turning after cancel (true positive)")
    void coroutineCancellationSwallowingFiresWhenTheLoopCatchesException() throws InterruptedException {
        CoroutineCancellationSwallowingDetector detector = new CoroutineCancellationSwallowingDetector();
        int zombieTurns = turnsAfterCancel(detector, false);

        assertTrue(zombieTurns > 0, "premise: the loop went on after its job was cancelled");
        var report = detector.analyze();
        assertTrue(report.structuredViolations.stream()
                        .anyMatch(v -> "swallowedCancellation".equals(v.attributes().get("issue"))
                                && "poll loop".equals(v.attributes().get("step"))),
                "the cancelled loop caught its own cancellation and went round again: " + report);
    }

    @Test
    @DisplayName("coroutine cancellation: the same loop rethrowing CancellationException stays silent (true negative)")
    void coroutineCancellationSwallowingStaysSilentWhenTheLoopRethrows() throws InterruptedException {
        CoroutineCancellationSwallowingDetector detector = new CoroutineCancellationSwallowingDetector();
        int zombieTurns = turnsAfterCancel(detector, true);

        assertEquals(0, zombieTurns, "premise: the loop stopped at the first turn after cancel");
        assertFalse(detector.analyze().hasIssues(),
                "the loop rethrew its cancellation: " + detector.analyze());
    }

    // ---- UnstructuredCoroutineLeakDetector (#2171) ----

    /** A Job whose isActive() is its worker thread's, as a launched coroutine's is its body's. */
    public static final class ThreadJob {
        private final Thread worker;

        ThreadJob(Thread worker) {
            this.worker = worker;
        }

        public boolean isActive() {
            return worker.isAlive();
        }
    }

    /**
     * A price refresher that polls in the background. The fire-and-forget version is launched and
     * left running, as a GlobalScope.launch is; the owned version is stopped by its owner, as a
     * scope's cancel() in close() stops it, before the run ends. Returns the stop handle so the
     * test can end the leaked loop after the verdict.
     */
    private static Runnable launchRefresher(UnstructuredCoroutineLeakDetector detector, boolean ownerCloses)
            throws InterruptedException {
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicInteger refreshes = new java.util.concurrent.atomic.AtomicInteger();
        Thread worker = new Thread(() -> {
            while (!stop.get()) {
                refreshes.incrementAndGet();
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "price-refresher");
        worker.setDaemon(true);
        worker.start();
        detector.recordLaunched(new ThreadJob(worker), "refreshInBackground");
        while (refreshes.get() < 2) {
            Thread.sleep(1);
        }
        Runnable close = () -> {
            stop.set(true);
            try {
                worker.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        if (ownerCloses) {
            close.run();
        }
        return close;
    }

    @Test
    @DisplayName("unstructured coroutine: a fire-and-forget refresher still running after the run (true positive)")
    void unstructuredCoroutineLeakFiresWhenTheRefresherIsLeftRunning() throws InterruptedException {
        UnstructuredCoroutineLeakDetector detector = new UnstructuredCoroutineLeakDetector();
        Runnable close = launchRefresher(detector, false);
        try {
            var report = detector.analyze();
            assertTrue(report.structuredViolations.stream()
                            .anyMatch(v -> "refreshInBackground".equals(v.attributes().get("site"))),
                    "nothing stopped the refresher before the run ended: " + report);
        } finally {
            close.run();
        }
    }

    @Test
    @DisplayName("unstructured coroutine: the same refresher stopped by its owner before the run ends stays silent (true negative)")
    void unstructuredCoroutineLeakStaysSilentWhenTheOwnerStopsIt() throws InterruptedException {
        UnstructuredCoroutineLeakDetector detector = new UnstructuredCoroutineLeakDetector();
        launchRefresher(detector, true);

        assertFalse(detector.analyze().hasIssues(),
                "the owner stopped the refresher before the run ended: " + detector.analyze());
    }

    // ---- KotlinFlowAndChannelConcurrencyDetector (#2172) ----

    /** A hand-written collector that counts events without synchronization, as a FlowCollector may. */
    private static final class CountingSink {
        int events;

        void emit(KotlinFlowAndChannelConcurrencyDetector detector, CountDownLatch inside, CountDownLatch both) {
            detector.recordEmitStart(this, null);
            try {
                inside.countDown();
                both.await(200, TimeUnit.MILLISECONDS);
                events++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                detector.recordEmitEnd(this, null);
            }
        }
    }

    /**
     * Two producers hand events to one sink. Emitting directly, each producer calls the sink's emit
     * from its own thread, and a latch holds the first inside emit until the second has entered.
     * Funnelled, the producers put their events on a queue and one collecting thread emits them, as
     * channelFlow's single collector does. Returns the events the sink counted.
     */
    private static int twoProducersIntoOneSink(KotlinFlowAndChannelConcurrencyDetector detector, boolean funnelled)
            throws InterruptedException {
        CountingSink sink = new CountingSink();
        CountDownLatch both = new CountDownLatch(funnelled ? 1 : 2);
        if (funnelled) {
            java.util.concurrent.BlockingQueue<Integer> queue = new java.util.concurrent.LinkedBlockingQueue<>();
            Thread collector = new Thread(() -> {
                for (int i = 0; i < 2; i++) {
                    try {
                        queue.take();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    sink.emit(detector, both, new CountDownLatch(0));
                }
            }, "flow-collector");
            collector.start();
            Thread a = new Thread(() -> queue.add(1), "producer-a");
            Thread b = new Thread(() -> queue.add(2), "producer-b");
            a.start();
            b.start();
            a.join();
            b.join();
            collector.join(5_000);
        } else {
            Thread a = new Thread(() -> sink.emit(detector, both, both), "producer-a");
            Thread b = new Thread(() -> sink.emit(detector, both, both), "producer-b");
            a.start();
            b.start();
            a.join();
            b.join();
        }
        return sink.events;
    }

    @Test
    @DisplayName("flow and channel: two producers emitting into one collector at once (true positive)")
    void kotlinFlowFiresWhenTwoProducersEmitAtOnce() throws InterruptedException {
        KotlinFlowAndChannelConcurrencyDetector detector = new KotlinFlowAndChannelConcurrencyDetector();
        int events = twoProducersIntoOneSink(detector, false);

        assertTrue(events >= 1, "premise: the producers emitted");
        var report = detector.analyze();
        assertTrue(report.structuredViolations.stream()
                        .anyMatch(v -> "concurrentEmit".equals(v.attributes().get("issue"))),
                "both producers were inside emit on the same sink: " + report);
    }

    @Test
    @DisplayName("flow and channel: the same events funnelled through one collecting thread stay silent (true negative)")
    void kotlinFlowStaysSilentWhenOneThreadEmits() throws InterruptedException {
        KotlinFlowAndChannelConcurrencyDetector detector = new KotlinFlowAndChannelConcurrencyDetector();
        int events = twoProducersIntoOneSink(detector, true);

        assertEquals(2, events, "premise: both events reached the sink");
        assertFalse(detector.analyze().hasIssues(),
                "one thread emitted every event: " + detector.analyze());
    }

    /**
     * A rendezvous hand-off on a SynchronousQueue standing in for Channel(0): the producer offers
     * three items, the consumer takes the first and stops. Left open, the producer is stuck in its
     * second send; closed, the consumer's close ends the producer's send. Returns the stop handle.
     */
    private static Runnable consumerStopsAfterOne(KotlinFlowAndChannelConcurrencyDetector detector, boolean closes)
            throws InterruptedException {
        java.util.concurrent.SynchronousQueue<Integer> channel = new java.util.concurrent.SynchronousQueue<>();
        Thread producer = new Thread(() -> {
            for (int i = 1; i <= 3; i++) {
                detector.recordChannelWaitStart(channel, "send");
                try {
                    channel.put(i);
                } catch (InterruptedException e) {
                    return;                                       // cancelled with the channel
                } finally {
                    detector.recordChannelWaitEnd(channel, "send");
                }
            }
        }, "producer");
        producer.setDaemon(true);
        producer.start();
        detector.recordChannelWaitStart(channel, "receive");
        try {
            channel.take();
        } finally {
            detector.recordChannelWaitEnd(channel, "receive");
        }
        Runnable close = () -> {
            detector.recordChannelClosed(channel);
            producer.interrupt();
            try {
                producer.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        if (closes) {
            close.run();
        } else {
            while (producer.getState() != Thread.State.WAITING) {
                Thread.sleep(1);                                  // the second send is parked
            }
        }
        return close;
    }

    @Test
    @DisplayName("flow and channel: a producer left in send after its consumer stopped (true positive)")
    void kotlinChannelFiresWhenTheProducerIsLeftInSend() throws InterruptedException {
        KotlinFlowAndChannelConcurrencyDetector detector = new KotlinFlowAndChannelConcurrencyDetector();
        Runnable close = consumerStopsAfterOne(detector, false);
        try {
            var report = detector.analyze();
            assertTrue(report.structuredViolations.stream()
                            .anyMatch(v -> "stuckChannelWaiter".equals(v.attributes().get("issue"))
                                    && Integer.valueOf(1).equals(v.attributes().get("senders"))),
                    "the producer was still in send on a channel nobody closed: " + report);
        } finally {
            close.run();
        }
    }

    @Test
    @DisplayName("flow and channel: the consumer that closes the channel when it stops stays silent (true negative)")
    void kotlinChannelStaysSilentWhenTheConsumerCloses() throws InterruptedException {
        KotlinFlowAndChannelConcurrencyDetector detector = new KotlinFlowAndChannelConcurrencyDetector();
        consumerStopsAfterOne(detector, true);

        assertFalse(detector.analyze().hasIssues(),
                "the consumer closed the channel: " + detector.analyze());
    }

    /**
     * A virtual thread calls a native function that blocks for 15 ms; the sleep inside the
     * recorded span stands for the function waiting in the kernel. Called directly, the virtual
     * thread holds its carrier for the call; offloaded, a platform thread makes the call and the
     * virtual thread waits for the result, which parks it. Returns the calls made.
     */
    private static int nativeCallFromAVirtualThread(VirtualThreadNativeCarrierHoldDetector detector,
                                                     boolean offloaded) throws Exception {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        Runnable nativeCall = () -> {
            detector.recordNativeEnter("sqlite3_step");
            try {
                Thread.sleep(15);
                calls.incrementAndGet();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                detector.recordNativeExit("sqlite3_step");
            }
        };
        try (var platform = java.util.concurrent.Executors.newFixedThreadPool(1)) {
            Thread vt = Thread.ofVirtual().start(() -> {
                if (offloaded) {
                    try {
                        platform.submit(nativeCall).get();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                } else {
                    nativeCall.run();
                }
            });
            vt.join();
        }
        return calls.get();
    }

    @Test
    @DisplayName("native carrier hold: a virtual thread blocking 15 ms in a native call (true positive)")
    void nativeHoldFiresOnAVirtualThread() throws Exception {
        VirtualThreadNativeCarrierHoldDetector detector = new VirtualThreadNativeCarrierHoldDetector();
        int calls = nativeCallFromAVirtualThread(detector, false);

        assertEquals(1, calls, "premise: the native call ran");
        var report = detector.analyze();
        assertTrue(report.structuredViolations.stream()
                        .anyMatch(v -> "longNativeHold".equals(v.attributes().get("issue"))),
                "the virtual thread held its carrier for the call: " + report);
    }

    @Test
    @DisplayName("native carrier hold: the same call offloaded to a platform thread stays silent (true negative)")
    void nativeHoldStaysSilentWhenOffloaded() throws Exception {
        VirtualThreadNativeCarrierHoldDetector detector = new VirtualThreadNativeCarrierHoldDetector();
        int calls = nativeCallFromAVirtualThread(detector, true);

        assertEquals(1, calls, "premise: the native call ran");
        assertFalse(detector.analyze().hasIssues(),
                "a platform thread made the call: " + detector.analyze());
    }

    /**
     * Two virtual threads each make a 15 ms native call, against two carriers. Unbounded, both
     * hold a carrier at once; behind a Semaphore of one, they take turns. Returns the calls made.
     *
     * <p>Each call waits, inside, until both are inside or 200 ms passed, so the unbounded pair
     * overlaps however late the scheduler starts the second thread: two bare 15 ms sleeps missed
     * each other under a loaded full-suite run. Behind the Semaphore of one the wait runs out,
     * since the second cannot enter while the first holds the permit.
     */
    private static int twoVirtualThreadsInNative(VirtualThreadNativeCarrierHoldDetector detector,
                                                  java.util.concurrent.Semaphore permits) throws InterruptedException {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch inside = new java.util.concurrent.CountDownLatch(2);
        Runnable call = () -> {
            try {
                start.await();
                permits.acquire();
                try {
                    detector.recordNativeEnter("rocksdb_get");
                    try {
                        inside.countDown();
                        inside.await(200, java.util.concurrent.TimeUnit.MILLISECONDS);
                        Thread.sleep(15);
                        calls.incrementAndGet();
                    } finally {
                        detector.recordNativeExit("rocksdb_get");
                    }
                } finally {
                    permits.release();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        Thread a = Thread.ofVirtual().start(call);
        Thread b = Thread.ofVirtual().start(call);
        start.countDown();
        a.join();
        b.join();
        return calls.get();
    }

    @Test
    @DisplayName("native carrier hold: as many virtual threads in native calls as carriers (true positive)")
    void nativeExhaustionFiresWhenEveryCarrierIsHeld() throws InterruptedException {
        VirtualThreadNativeCarrierHoldDetector detector = new VirtualThreadNativeCarrierHoldDetector(2);
        int calls = twoVirtualThreadsInNative(detector, new java.util.concurrent.Semaphore(2));

        assertEquals(2, calls, "premise: both calls ran");
        var report = detector.analyze();
        assertTrue(report.structuredViolations.stream()
                        .anyMatch(v -> "nativeCarrierExhaustion".equals(v.attributes().get("issue"))),
                "both carriers were held inside native calls: " + report);
    }

    @Test
    @DisplayName("native carrier hold: a Semaphore below the carrier count stays silent on exhaustion (true negative)")
    void nativeExhaustionStaysSilentBehindASemaphore() throws InterruptedException {
        VirtualThreadNativeCarrierHoldDetector detector = new VirtualThreadNativeCarrierHoldDetector(2);
        int calls = twoVirtualThreadsInNative(detector, new java.util.concurrent.Semaphore(1));

        assertEquals(2, calls, "premise: both calls ran");
        assertTrue(detector.analyze().structuredViolations.stream()
                        .noneMatch(v -> "nativeCarrierExhaustion".equals(v.attributes().get("issue"))),
                "one call at a time held a carrier: " + detector.analyze());
    }

    /**
     * One thread holds the stock lock the way {@code outer} takes it while another tries
     * {@code lock.tryLock()}. Returns whether the second got in, which is whether the two ways exclude
     * each other.
     */
    private static boolean secondThreadGetsIn(IntrinsicMonitorOnSynchronizerDetector detector,
            java.util.concurrent.locks.ReentrantLock lock, boolean throughTheMonitor) throws InterruptedException {
        java.util.concurrent.atomic.AtomicBoolean gotIn = new java.util.concurrent.atomic.AtomicBoolean();
        Thread other = new Thread(() -> {
            if (lock.tryLock()) {
                try {
                    detector.recordApiUse(lock, "stock");
                    gotIn.set(true);
                } finally {
                    lock.unlock();
                }
            }
        });
        if (throughTheMonitor) {
            synchronized (lock) {
                detector.recordMonitorEnter(lock, "stock");
                other.start();
                other.join();
            }
        } else {
            lock.lock();
            try {
                detector.recordApiUse(lock, "stock");
                other.start();
                other.join();
            } finally {
                lock.unlock();
            }
        }
        return gotIn.get();
    }

    @Test
    @DisplayName("intrinsic monitor on a synchronizer: synchronized (lock) beside lock.tryLock() (true positive)")
    void intrinsicMonitorFiresWhenALockIsAlsoAMonitor() throws InterruptedException {
        IntrinsicMonitorOnSynchronizerDetector detector = new IntrinsicMonitorOnSynchronizerDetector();

        assertTrue(secondThreadGetsIn(detector, new java.util.concurrent.locks.ReentrantLock(), true),
                "premise: a thread took the lock while another was inside synchronized (lock)");
        var report = detector.analyze();
        assertTrue(report.structuredViolations.stream()
                        .anyMatch(v -> "bypassedLock".equals(v.attributes().get("issue"))),
                "both were inside at once: " + report);
    }

    @Test
    @DisplayName("intrinsic monitor on a synchronizer: both sides through the lock stay silent (true negative)")
    void intrinsicMonitorStaysSilentWhenBothSidesLock() throws InterruptedException {
        IntrinsicMonitorOnSynchronizerDetector detector = new IntrinsicMonitorOnSynchronizerDetector();

        assertFalse(secondThreadGetsIn(detector, new java.util.concurrent.locks.ReentrantLock(), false),
                "premise: the lock excluded the second thread");
        assertFalse(detector.analyze().hasIssues(), "the lock was used as a lock: " + detector.analyze());
    }

    /**
     * Submits past a pool whose one worker and one queue slot are taken, lets the pool finish, and
     * returns whether the third future ever completed.
     */
    private static boolean thirdFutureCompletes(DiscardedTaskFutureDetector detector,
            java.util.concurrent.RejectedExecutionHandler handler) throws Exception {
        var gate = new java.util.concurrent.CountDownLatch(1);
        var running = new java.util.concurrent.CountDownLatch(1);
        var pool = new java.util.concurrent.ThreadPoolExecutor(1, 1, 1, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(1), handler);
        pool.submit(() -> {
            running.countDown();
            gate.await();
            return null;
        });
        running.await();
        pool.submit(() -> "queued");
        java.util.concurrent.Future<String> third = pool.submit(() -> "third");
        detector.recordSubmitted(pool, third, "loader");
        detector.recordWait(third);
        gate.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS), "the pool ended");
        return third.isDone();
    }

    @Test
    @DisplayName("discarded task future: DiscardPolicy on a full pool (true positive)")
    void discardedTaskFutureFiresOnASilentDrop() throws Exception {
        DiscardedTaskFutureDetector detector = new DiscardedTaskFutureDetector();

        assertFalse(thirdFutureCompletes(detector, new java.util.concurrent.ThreadPoolExecutor.DiscardPolicy()),
                "premise: the pool ended and the future is still incomplete");
        var report = detector.analyze();
        assertTrue(report.structuredViolations.stream()
                        .anyMatch(v -> "waitOnDiscardedTask".equals(v.attributes().get("issue"))),
                "a wait on that future never ends: " + report);
    }

    @Test
    @DisplayName("discarded task future: CallerRunsPolicy on the same full pool stays silent (true negative)")
    void discardedTaskFutureStaysSilentWhenTheCallerRuns() throws Exception {
        DiscardedTaskFutureDetector detector = new DiscardedTaskFutureDetector();

        assertTrue(thirdFutureCompletes(detector, new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy()),
                "premise: the submitting thread ran the task");
        assertFalse(detector.analyze().hasIssues(), "no task was dropped: " + detector.analyze());
    }

    /** Two threads at once each walk the loader {@code source} gives them and record it. */
    private static SharedServiceLoaderDetector.Report loadersWalked(
            java.util.function.Supplier<java.util.ServiceLoader<java.nio.file.spi.FileSystemProvider>> source)
            throws InterruptedException {
        SharedServiceLoaderDetector detector = new SharedServiceLoaderDetector();
        var start = new java.util.concurrent.CyclicBarrier(2);
        Runnable walk = () -> {
            var loader = source.get();
            try {
                start.await();
                detector.recordAccess(loader, "providers", "iterator");
                loader.iterator().forEachRemaining(provider -> { });
            } catch (Exception raced) { // NOPMD - the race throwing is the bug; the record already happened
                return;
            }
        };
        Thread first = new Thread(walk);
        Thread second = new Thread(walk);
        first.start();
        second.start();
        first.join();
        second.join();
        return detector.analyze();
    }

    @Test
    @DisplayName("shared service loader: two threads walk one loader (true positive)")
    void sharedServiceLoaderFiresOnOneLoader() throws InterruptedException {
        var shared = java.util.ServiceLoader.load(java.nio.file.spi.FileSystemProvider.class);
        var report = loadersWalked(() -> shared);
        assertTrue(report.hasIssues(), "both threads found providers in one loader's plain fields: " + report);
    }

    @Test
    @DisplayName("shared service loader: a loader per thread stays silent (true negative)")
    void sharedServiceLoaderStaysSilentPerThread() throws InterruptedException {
        var report = loadersWalked(() -> java.util.ServiceLoader.load(java.nio.file.spi.FileSystemProvider.class));
        assertFalse(report.hasIssues(), "no loader was shared: " + report);
    }

    /** Gives a pool of 1 to 4 threads three tasks that hold their threads; returns how many it has then. */
    private static int threadsForThreeTasks(UnreachableMaxPoolSizeDetector detector,
            java.util.concurrent.BlockingQueue<Runnable> queue) throws InterruptedException {
        var gate = new java.util.concurrent.CountDownLatch(1);
        var running = new java.util.concurrent.CountDownLatch(1);
        var pool = new java.util.concurrent.ThreadPoolExecutor(1, 4, 1, java.util.concurrent.TimeUnit.SECONDS, queue);
        Runnable task = () -> {
            running.countDown();
            try {
                gate.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        try {
            pool.execute(task);
            running.await();
            for (int i = 0; i < 2; i++) {
                pool.execute(task);
                detector.recordTaskSubmitted(pool, "orders");
            }
            return pool.getPoolSize();
        } finally {
            gate.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("unreachable max pool size: tasks wait on an unbounded queue (true positive)")
    void unreachableMaxPoolSizeFiresOnAnUnboundedQueue() throws InterruptedException {
        UnreachableMaxPoolSizeDetector detector = new UnreachableMaxPoolSizeDetector();

        assertEquals(1, threadsForThreeTasks(detector, new java.util.concurrent.LinkedBlockingQueue<>()),
                "premise: two tasks wait and the pool did not grow");
        assertTrue(detector.analyze().hasIssues(), "the maximum of four is out of reach: " + detector.analyze());
    }

    @Test
    @DisplayName("unreachable max pool size: a bounded queue lets the pool grow (true negative)")
    void unreachableMaxPoolSizeStaysSilentOnABoundedQueue() throws InterruptedException {
        UnreachableMaxPoolSizeDetector detector = new UnreachableMaxPoolSizeDetector();

        assertEquals(2, threadsForThreeTasks(detector, new java.util.concurrent.ArrayBlockingQueue<>(1)),
                "premise: the full queue made the pool grow");
        assertFalse(detector.analyze().hasIssues(), "the pool grew: " + detector.analyze());
    }

    @Test
    @DisplayName("blocking cleaner action: the Cleaner's thread sleeps (true positive)")
    void blockingCleanerActionFiresOnTheCleanersThread() throws InterruptedException {
        BlockingCleanerActionDetector detector = new BlockingCleanerActionDetector();
        var ran = new java.util.concurrent.CountDownLatch(1);
        java.lang.ref.Cleaner.create().register(new Object(), sleepingRelease(detector, ran));
        for (int i = 0; i < 500 && ran.getCount() > 0; i++) {
            System.gc();
            ran.await(20, java.util.concurrent.TimeUnit.MILLISECONDS);
        }

        assertEquals(0, ran.getCount(), "premise: the object was collected and its action ran");
        assertTrue(detector.analyze().hasIssues(), "every other cleanup waited: " + detector.analyze());
    }

    @Test
    @DisplayName("blocking cleaner action: clean() runs the same action on its caller (true negative)")
    void blockingCleanerActionStaysSilentOnTheCaller() {
        BlockingCleanerActionDetector detector = new BlockingCleanerActionDetector();
        var ran = new java.util.concurrent.CountDownLatch(1);
        java.lang.ref.Cleaner.create().register(new Object(), sleepingRelease(detector, ran)).clean();

        assertEquals(0, ran.getCount(), "premise: the action ran");
        assertFalse(detector.analyze().hasIssues(), "only the caller waited: " + detector.analyze());
    }

    private static Runnable sleepingRelease(BlockingCleanerActionDetector detector,
            java.util.concurrent.CountDownLatch ran) {
        return () -> {
            detector.recordBlockingCall("Thread.sleep");
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ran.countDown();
        };
    }

    /** Two threads each write {@code model} if they find it missing; a lock covers both steps when given. */
    private static void downloadOnTwoThreads(FileCheckThenActDetector detector, java.nio.file.Path model,
            @org.jspecify.annotations.Nullable Object lock) throws InterruptedException {
        var bothChecked = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.Callable<Void> download = () -> {
            if (!java.nio.file.Files.exists(model)) {
                detector.recordCheckedAbsent(model);
                if (lock == null) {
                    bothChecked.await();
                }
                detector.recordWrite(model);
                java.nio.file.Files.write(model, new byte[8]);
            }
            return null;
        };
        Runnable body = () -> {
            try {
                if (lock == null) {
                    download.call();
                } else {
                    synchronized (lock) {
                        download.call();
                    }
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        Thread first = new Thread(body);
        Thread second = new Thread(body);
        first.start();
        second.start();
        first.join();
        second.join();
    }

    @Test
    @DisplayName("file check then act: two threads find no file and both write it (true positive)")
    void fileCheckThenActFiresOnTwoWrites(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws InterruptedException {
        FileCheckThenActDetector detector = new FileCheckThenActDetector();
        downloadOnTwoThreads(detector, dir.resolve("model.bin"), null);

        assertTrue(detector.analyze().hasIssues(), "the second write rested on a stale check: " + detector.analyze());
    }

    @Test
    @DisplayName("file check then act: one lock over the check and the write (true negative)")
    void fileCheckThenActStaysSilentUnderALock(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws InterruptedException {
        FileCheckThenActDetector detector = new FileCheckThenActDetector();
        downloadOnTwoThreads(detector, dir.resolve("model.bin"), new Object());

        assertFalse(detector.analyze().hasIssues(), "the second thread found the file: " + detector.analyze());
    }

    /** Two threads load one key of a shared map, inside the map's function or before the call. */
    private static ConcurrentMapBlockingComputeDetector loadOnTwoThreads(boolean insideTheFunction)
            throws InterruptedException {
        var detector = new ConcurrentMapBlockingComputeDetector();
        var map = new java.util.concurrent.ConcurrentHashMap<String, Integer>();
        java.util.function.ToIntFunction<String> load = key -> {
            detector.recordBlockingCall(map, "HttpClient.send");
            return key.length();
        };
        Runnable body = () -> {
            detector.recordCompute(map);
            if (insideTheFunction) {
                map.computeIfAbsent("key", load::applyAsInt);
            } else {
                int loaded = load.applyAsInt("key");
                map.computeIfAbsent("key", key -> loaded);
            }
        };
        Thread first = new Thread(body);
        Thread second = new Thread(body);
        first.start();
        second.start();
        first.join();
        second.join();
        assertEquals(3, map.get("key"), "premise: the key was loaded");
        return detector;
    }

    @Test
    @DisplayName("concurrent map blocking compute: the function calls a remote service (true positive)")
    void concurrentMapBlockingComputeFiresInsideTheFunction() throws InterruptedException {
        var report = loadOnTwoThreads(true).analyze();

        assertTrue(report.hasIssues(), "the bin was locked for the whole call: " + report);
    }

    @Test
    @DisplayName("concurrent map blocking compute: the same call before the map is asked (true negative)")
    void concurrentMapBlockingComputeStaysSilentOutsideTheFunction() throws InterruptedException {
        var report = loadOnTwoThreads(false).analyze();

        assertFalse(report.hasIssues(), "no bin was locked: " + report);
    }

    /** Completes a future whose dependent takes a second lock, with the first one held or released. */
    private static CompletableFutureCompleteUnderLockDetector completeWithAnAudit(boolean underTheLock) {
        var detector = new CompletableFutureCompleteUnderLockDetector();
        var desk = new java.util.concurrent.locks.ReentrantLock();
        var audit = new java.util.concurrent.locks.ReentrantLock();
        var confirmation = new java.util.concurrent.CompletableFuture<String>();
        var audited = confirmation.thenAccept(order -> {
            detector.enterDependent("audit");
            audit.lock();
            try {
                detector.recordLockAcquired(audit);
            } finally {
                audit.unlock();
            }
            detector.exitDependent();
        });
        desk.lock();
        if (!underTheLock) {
            desk.unlock();
        }
        try {
            detector.enterComplete(desk);
            confirmation.complete("ok");
            detector.exitComplete();
        } finally {
            if (underTheLock) {
                desk.unlock();
            }
        }
        assertTrue(audited.isDone(), "premise: the dependent ran inside complete");
        return detector;
    }

    @Test
    @DisplayName("completable future complete under lock: the dependent takes a second lock (true positive)")
    void completableFutureCompleteUnderLockFiresWithTheLockHeld() {
        var report = completeWithAnAudit(true).analyze();

        assertTrue(report.hasIssues(), "the dependent ran with the desk locked: " + report);
    }

    @Test
    @DisplayName("completable future complete under lock: completed after the unlock (true negative)")
    void completableFutureCompleteUnderLockStaysSilentAfterTheUnlock() {
        var report = completeWithAnAudit(false).analyze();

        assertFalse(report.hasIssues(), "nothing was held: " + report);
    }

    /** One thread changes a list, another reads it through a view, with or without the list's monitor held. */
    private static UnmodifiableViewBackingMutationDetector changeAndReadThroughAView(boolean locked)
            throws InterruptedException {
        var detector = new UnmodifiableViewBackingMutationDetector();
        var items = new java.util.ArrayList<>(java.util.List.of("tea"));
        var view = java.util.Collections.unmodifiableList(items);
        Runnable change = () -> {
            detector.recordBackingWrite(items);
            items.set(0, "milk");
        };
        Runnable read = () -> {
            detector.recordViewRead(view, items);
            assertEquals(1, view.size());
        };
        for (Runnable work : java.util.List.of(change, read)) {
            Thread worker = new Thread(() -> {
                if (locked) {
                    synchronized (items) {
                        work.run();
                    }
                } else {
                    work.run();
                }
            });
            worker.start();
            worker.join();
        }
        return detector;
    }

    @Test
    @DisplayName("unmodifiable view: read while another thread changes its list (true positive)")
    void unmodifiableViewBackingMutationFiresWithoutALock() throws InterruptedException {
        var report = changeAndReadThroughAView(false).analyze();

        assertTrue(report.hasIssues(), "nothing ordered the read after the change: " + report);
    }

    @Test
    @DisplayName("unmodifiable view: both under the list's monitor (true negative)")
    void unmodifiableViewBackingMutationStaysSilentUnderOneLock() throws InterruptedException {
        var report = changeAndReadThroughAView(true).analyze();

        assertFalse(report.hasIssues(), "one lock guards both: " + report);
    }

    /** Runs a recorded task that sets the context class loader of this thread, and may put the old one back. */
    private static ThreadContextClassLoaderLeakDetector runInAPluginsLoader(boolean putBack) {
        var detector = new ThreadContextClassLoaderLeakDetector();
        Thread me = Thread.currentThread();
        ClassLoader before = me.getContextClassLoader();
        detector.recordTaskStart();
        me.setContextClassLoader(new java.net.URLClassLoader("reports", new java.net.URL[0], before));
        if (putBack) {
            me.setContextClassLoader(before);
        }
        detector.recordTaskEnd();
        me.setContextClassLoader(before);
        return detector;
    }

    @Test
    @DisplayName("context class loader: left on the thread by a task (true positive)")
    void threadContextClassLoaderLeakFiresWhenItIsLeft() {
        var report = runInAPluginsLoader(false).analyze();

        assertTrue(report.hasIssues(), "the next task has the plugin's class loader: " + report);
    }

    @Test
    @DisplayName("context class loader: put back by the task (true negative)")
    void threadContextClassLoaderLeakStaysSilentWhenItIsPutBack() {
        var report = runInAPluginsLoader(true).analyze();

        assertFalse(report.hasIssues(), "the thread is as it was: " + report);
    }

    @Test
    @DisplayName("Cleaner action: a lambda over its own object (true positive)")
    void cleanerSelfReferenceLeakFiresOnAnActionThatHoldsItsObject() {
        var detector = new CleanerSelfReferenceLeakDetector();
        StringBuilder handle = new StringBuilder("open");
        detector.recordRegistration(handle, () -> handle.setLength(0));

        var report = detector.analyze();
        assertTrue(report.hasIssues(), "the action keeps the object it waits for: " + report);
    }

    @Test
    @DisplayName("Cleaner action: a lambda over what it frees (true negative)")
    void cleanerSelfReferenceLeakStaysSilentOnAnActionThatDoesNot() {
        var detector = new CleanerSelfReferenceLeakDetector();
        StringBuilder handle = new StringBuilder("open");
        AtomicBoolean open = new AtomicBoolean(true);
        detector.recordRegistration(handle, () -> open.set(false));

        var report = detector.analyze();
        assertFalse(report.hasIssues(), "the object can go: " + report);
    }

    /** Two threads that record a wrap of one engine, inside its monitor or not. */
    private static SharedSslEngineDetector wrapOnTwoThreads(boolean locked) throws Exception {
        var detector = new SharedSslEngineDetector();
        var engine = javax.net.ssl.SSLContext.getDefault().createSSLEngine();
        Runnable wrapping = () -> {
            if (locked) {
                synchronized (engine) {
                    detector.recordWrap(engine, "tls", Thread.currentThread());
                }
            } else {
                detector.recordWrap(engine, "tls", Thread.currentThread());
            }
        };
        wrapping.run();
        Thread other = new Thread(wrapping, "tls-other");
        other.start();
        other.join();
        return detector;
    }

    @Test
    @DisplayName("SSLEngine: two threads wrap (true positive)")
    void sharedSslEngineFiresOnTwoThreadsThatWrap() throws Exception {
        var report = wrapOnTwoThreads(false).analyze();

        assertTrue(report.hasIssues(), "the records may be sent out of order: " + report);
    }

    @Test
    @DisplayName("SSLEngine: two threads wrap under its monitor (true negative)")
    void sharedSslEngineStaysSilentUnderOneLock() throws Exception {
        var report = wrapOnTwoThreads(true).analyze();

        assertFalse(report.hasIssues(), "one thread at a time: " + report);
    }

    /** Records a park that names {@code lock}, on this thread. */
    private static LockSupportMisuseDetector parkNaming(Object lock) {
        var detector = new LockSupportMisuseDetector();
        detector.recordPark(lock);
        detector.recordParkReturned();
        return detector;
    }

    @Test
    @DisplayName("LockSupport: parked inside a monitor (true positive)")
    void lockSupportMisuseFiresOnAParkInsideAMonitor() {
        Object monitor = new Object();
        synchronized (monitor) {
            var report = parkNaming(monitor).analyze();
            assertTrue(report.hasIssues(), "park releases nothing: " + report);
        }
    }

    @Test
    @DisplayName("LockSupport: parked outside it (true negative)")
    void lockSupportMisuseStaysSilentOutsideTheMonitor() {
        var report = parkNaming(new Object()).analyze();

        assertFalse(report.hasIssues(), "nobody is kept out: " + report);
    }

    /** Records a swap that expected {@code expected} and found an equal number in another box. */
    private static AtomicReferenceValueIdentityCasDetector swapLostWith(Long expected, boolean readBefore) {
        var detector = new AtomicReferenceValueIdentityCasDetector();
        if (readBefore) {
            detector.recordInReference(expected);
        }
        detector.recordRefused("AtomicReference", expected, Long.valueOf(1000));
        return detector;
    }

    @Test
    @DisplayName("AtomicReference: a swap that expects a new box (true positive)")
    void atomicReferenceValueIdentityCasFiresOnANewBox() {
        var report = swapLostWith(Long.valueOf(1000), false).analyze();

        assertTrue(report.hasIssues(), "no retry with it wins: " + report);
    }

    @Test
    @DisplayName("AtomicReference: a swap that expects the object it read (true negative)")
    void atomicReferenceValueIdentityCasStaysSilentOnTheObjectRead() {
        var report = swapLostWith(Long.valueOf(1000), true).analyze();

        assertFalse(report.hasIssues(), "it was replaced by an equal one since: " + report);
    }

    /** Records one load by each of two threads. */
    private static NonParallelCapableClassLoaderDetector loadedByTwo(ClassLoader loader) throws InterruptedException {
        var detector = new NonParallelCapableClassLoaderDetector();
        for (int i = 0; i < 2; i++) {
            Thread thread = new Thread(() -> {
                detector.enterLoad(loader);
                detector.exitLoad();
            });
            thread.start();
            thread.join();
        }
        return detector;
    }

    @Test
    @DisplayName("ClassLoader: shared and not registered as parallel capable (true positive)")
    void nonParallelCapableClassLoaderFiresOnASharedLoader() throws InterruptedException {
        var report = loadedByTwo(new java.net.URLClassLoader(new java.net.URL[0]) { }).analyze();

        assertTrue(report.hasIssues(), "a subclass has to register itself: " + report);
    }

    @Test
    @DisplayName("ClassLoader: shared and registered (true negative)")
    void nonParallelCapableClassLoaderStaysSilentOnARegisteredLoader() throws InterruptedException {
        var report = loadedByTwo(new java.net.URLClassLoader(new java.net.URL[0])).analyze();

        assertFalse(report.hasIssues(), "it locks the one class name: " + report);
    }

    /** Records a hook in each of two rounds. */
    private static ShutdownHookMisuseDetector hookInEachRound(boolean removed) {
        var detector = new ShutdownHookMisuseDetector();
        for (int i = 0; i < 2; i++) {
            detector.markInvocationStart();
            Thread hook = new Thread(() -> { });
            detector.recordRegistered(hook);
            if (removed) {
                detector.recordRemoved(hook);
            }
        }
        return detector;
    }

    @Test
    @DisplayName("Shutdown hooks: one more each round (true positive)")
    void shutdownHookMisuseFiresOnHooksThatStay() {
        var report = hookInEachRound(false).analyze();

        assertTrue(report.hasIssues(), "the JVM keeps both: " + report);
    }

    @Test
    @DisplayName("Shutdown hooks: each removed again (true negative)")
    void shutdownHookMisuseStaysSilentOnRemovedHooks() {
        var report = hookInEachRound(true).analyze();

        assertFalse(report.hasIssues(), "none is left: " + report);
    }
}
