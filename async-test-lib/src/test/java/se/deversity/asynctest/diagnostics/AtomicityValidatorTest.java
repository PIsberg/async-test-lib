package se.deversity.asynctest.diagnostics;

import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for AtomicityValidator.
 */
public class AtomicityValidatorTest {

    @Test
    void noRecordingsReturnNoIssues() {
        AtomicityValidator validator = new AtomicityValidator();

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();

        assertNotNull(report);
        assertFalse(report.hasIssues(), "No recordings — should report no issues");
        assertTrue(report.checkThenActViolations.isEmpty());
        assertTrue(report.unsafeFieldAccesses.isEmpty());
        assertTrue(report.totcouRaces.isEmpty());
    }

    @Test
    void singleThreadNoViolations() {
        AtomicityValidator validator = new AtomicityValidator();

        validator.recordCompoundOperationStart("increment");
        validator.recordFieldAccess("counter", 0, false);  // read 0
        validator.recordFieldAccess("counter", 1, true);   // write 1
        validator.recordCompoundOperationEnd("increment");

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();

        // Single thread — no cross-thread unsafeFieldAccesses
        assertFalse(report.unsafeFieldAccesses.stream()
                .anyMatch(s -> s.contains("2 threads")),
                "Single-thread compound operation must not be flagged for cross-thread race");
    }

    /** One lost update of each kind the validator knows, on {@code name}. */
    private static void recordOneOfEach(AtomicityValidator validator, String name) {
        validator.recordCompoundOperationStart(name);
        validator.recordFieldAccess(name, 0, false);
        validator.recordFieldAccess(name, 1, true);
        validator.recordCompoundOperationEnd(name);
        for (long thread = 101; thread <= 102; thread++) {
            validator.recordFieldAccess(name, 0, false, thread);
            validator.recordFieldAccess(name, 1, true, thread);
            validator.recordFieldAccessUnderLocks(name, 1, true, thread, 0L);
            validator.recordFieldAccessOn(validator, name, 1, true);
        }
        validator.recordOwnershipOffered(1, 2, 101);
        validator.recordOwnershipOfferedUnderLocks(1, 2, 101, 0L);
        validator.recordOwnershipTaken(1, 2, 102);
        validator.recordOwnershipTakenUnderLocks(1, 2, 102, 0L);
        validator.recordContainerDrained(2, 102);
    }

    @Test
    void anAccessWithoutANameIsNotRecorded() {
        AtomicityValidator validator = new AtomicityValidator();
        recordOneOfEach(validator, "");
        recordOneOfEach(validator, "  ");
        recordOneOfEach(validator, null);
        validator.forgetField(null);
        validator.forgetField(" ");

        assertFalse(validator.analyzeAtomicity().hasIssues(), () -> validator.analyzeAtomicity().toString());
        recordOneOfEach(validator, "counter");
        assertTrue(validator.analyzeAtomicity().hasIssues(), "premise: the same accesses of a named field are a finding");
    }

    /** Two coroutines read the field, suspend, and write it one after the other. */
    private static void recordALostUpdateAcrossASuspension(AtomicityValidator validator) {
        Object field = new Object();
        for (boolean write : new boolean[] {false, true}) {
            for (String coroutine : new String[] {"a", "b"}) {
                validator.recordCoroutineAccess(field, "counter", coroutine, write ? 2 : 1, write);
            }
        }
    }

    @Test
    void aDisabledValidatorRecordsNothingUntilItIsEnabled() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.disable();
        recordOneOfEach(validator, "counter");
        recordALostUpdateAcrossASuspension(validator);
        assertFalse(validator.detectCheckThenActViolation("counter", 1, 2, true));
        assertEquals(0, validator.ownershipTakes());

        validator.enable();
        assertFalse(validator.analyzeAtomicity().hasIssues(), () -> validator.analyzeAtomicity().toString());
        recordOneOfEach(validator, "counter");
        assertTrue(validator.analyzeAtomicity().hasIssues());
        AtomicityValidator enabled = new AtomicityValidator();
        recordALostUpdateAcrossASuspension(enabled);
        assertTrue(enabled.analyzeAtomicity().hasIssues(), "premise: an enabled one reports it");
    }

    @Test
    void aCheckThatFoundAnotherValueIsAViolationOnlyWhenItWasActedOn() {
        AtomicityValidator validator = new AtomicityValidator();
        assertFalse(validator.detectCheckThenActViolation("slot", null, null, true));
        assertFalse(validator.detectCheckThenActViolation("slot", "a", "a", true));
        assertFalse(validator.detectCheckThenActViolation("slot", "a", "b", false));
        assertFalse(validator.analyzeAtomicity().hasIssues());

        assertTrue(validator.detectCheckThenActViolation("slot", null, "b", true));
        assertTrue(validator.detectCheckThenActViolation("slot", "a", null, true));
        assertTrue(validator.analyzeAtomicity().hasIssues());
    }

    // ---- Harness-derived happens-before: rounds are ordered, cross-round pairs cannot race ----

    @Test
    void crossRoundAccessesOrderedByTheHarnessAreNotFlagged() {
        AtomicityValidator validator = new AtomicityValidator();

        validator.markInvocationStart();
        validator.recordFieldAccess("handoff", 1, true, 101L);   // round 1: thread 101 writes

        validator.markInvocationStart();
        validator.recordFieldAccess("handoff", 1, false, 202L);  // round 2: thread 202 reads

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();

        assertFalse(report.hasIssues(),
                "a write in round 1 and a read in round 2 are ordered by the harness's own "
                        + "latch/submit happens-before edges and must not be reported");
    }

    @Test
    void sameRoundMixedAccessStillFlaggedAfterEpochScoping() {
        AtomicityValidator validator = new AtomicityValidator();

        validator.markInvocationStart();
        validator.recordFieldAccess("state", 1, true, 101L);
        validator.recordFieldAccess("state", 1, false, 202L);

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();

        assertFalse(report.unsafeFieldAccesses.isEmpty(),
                "mixed read/write from two threads within one round must still be flagged");
    }

    @Test
    void checkThenActViolationDetected() {
        AtomicityValidator validator = new AtomicityValidator();

        // checkValue and expectedValue differ while wouldAct == true → violation
        boolean result = validator.detectCheckThenActViolation("flag", "A", "B", true);

        assertTrue(result, "Mismatched check/expected values should return true (violation detected)");

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertTrue(report.hasIssues(), "A recorded check-then-act violation must be present in the report");
        assertFalse(report.checkThenActViolations.isEmpty(),
                "checkThenActViolations must be non-empty after a detected violation");
    }

    @Test
    void compoundOperationStartEnd() {
        AtomicityValidator validator = new AtomicityValidator();

        // Start and end with no accesses in between — must not throw
        assertDoesNotThrow(() -> {
            validator.recordCompoundOperationStart("op");
            validator.recordCompoundOperationEnd("op");
        });

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertNotNull(report);
    }

    @Test
    void nullOperationNameHandled() {
        AtomicityValidator validator = new AtomicityValidator();

        // null or blank operation names must be silently ignored
        assertDoesNotThrow(() -> validator.recordCompoundOperationStart(null));
        assertDoesNotThrow(() -> validator.recordCompoundOperationEnd(null));
        assertDoesNotThrow(() -> validator.recordCompoundOperationStart(""));
        assertDoesNotThrow(() -> validator.recordCompoundOperationEnd(""));
    }

    @Test
    void disabledDetectorSkipsRecording() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.disable();

        validator.recordCompoundOperationStart("op");
        validator.recordFieldAccess("x", 1, false);
        validator.recordFieldAccess("x", 2, true);
        boolean violated = validator.detectCheckThenActViolation("y", "a", "b", true);

        assertFalse(violated, "Disabled validator should not detect violations");

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertFalse(report.hasIssues(), "Disabled validator must record nothing");
    }

    @Test
    void reportToStringContainsViolationInfo() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.detectCheckThenActViolation("balance", 100, 0, true);

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        String text = report.toString();

        assertNotNull(text);
        assertTrue(text.contains("ATOMICITY VIOLATIONS"), "toString() should contain violation header");
        assertTrue(text.contains("balance"), "toString() should name the violated field");
    }

    @Test
    void resetClearsState() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.detectCheckThenActViolation("x", 1, 2, true);

        validator.reset();

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertFalse(report.hasIssues(), "After reset() all recorded violations must be cleared");
    }

    @Test
    void analyze_delegatesToAnalyzeAtomicity() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.detectCheckThenActViolation("balance", 100, 0, true);

        AtomicityValidator.AtomicityReport viaAnalyze = validator.analyze();
        AtomicityValidator.AtomicityReport viaAnalyzeAtomicity = validator.analyzeAtomicity();

        assertEquals(viaAnalyzeAtomicity.hasIssues(), viaAnalyze.hasIssues());
        assertEquals(viaAnalyzeAtomicity.toString(), viaAnalyze.toString());
    }

    // ---- The lock is judged within one round ---------------------------------------------------
    //
    // A lock that guarded every access of one round says nothing about the next round's: the
    // harness ordered them. A different lock in each round is consistent locking, and two locks
    // inside one round are not.

    static final class Box {
        int value;
    }

    private static void onThreads(Runnable... bodies) throws InterruptedException {
        Thread[] threads = new Thread[bodies.length];
        for (int i = 0; i < bodies.length; i++) {
            threads[i] = new Thread(bodies[i], "worker-" + i);
        }
        for (Thread thread : threads) {
            thread.start();
        }
        for (Thread thread : threads) {
            thread.join();
        }
    }

    /** A read then a write of {@code box.value}, naming the owner, under {@code lock}. */
    private static Runnable ownerAwareIncrementUnder(AtomicityValidator validator, Box box, Object lock) {
        return () -> {
            synchronized (lock) {
                try (var held = HeldLocks.holding(lock)) {
                    validator.recordFieldAccessOn(box, "Box.value", box.value, false);
                    box.value++;
                    validator.recordFieldAccessOn(box, "Box.value", box.value, true);
                }
            }
        };
    }

    /** The same, recorded the way the agent's drain does: with the lock fingerprint. */
    private static Runnable fingerprintedIncrementUnder(AtomicityValidator validator, Object lock) {
        return () -> {
            long thread = Thread.currentThread().threadId();
            synchronized (lock) {
                try (var held = HeldLocks.holding(lock)) {
                    validator.recordFieldAccessUnderLocks("Box.count", null, false, thread,
                            HeldLocks.lockFingerprint(false));
                    validator.recordFieldAccessUnderLocks("Box.count", null, true, thread,
                            HeldLocks.lockFingerprint(true));
                }
            }
        };
    }

    /** A read then a write of {@code box.value}, naming the owner, with no lock held. */
    private static Runnable ownerAwareIncrementUnguarded(AtomicityValidator validator, Box box) {
        return () -> {
            validator.recordFieldAccessOn(box, "Box.value", box.value, false);
            box.value++;
            validator.recordFieldAccessOn(box, "Box.value", box.value, true);
        };
    }

    /** Two reads of {@code box.value}, naming the owner, under the read view of {@code rw}. */
    private static Runnable ownerAwareReadsUnderReadLock(AtomicityValidator validator, Box box,
                                                         java.util.concurrent.locks.ReentrantReadWriteLock rw) {
        return () -> {
            rw.readLock().lock();
            HeldLocks.acquired(rw, true);
            try {
                validator.recordFieldAccessOn(box, "Box.value", box.value, false);
                validator.recordFieldAccessOn(box, "Box.value", box.value, false);
            } finally {
                HeldLocks.released(rw, true);
                rw.readLock().unlock();
            }
        };
    }

    /** A read then a write of {@code box.value}, naming the owner, under the write view of {@code rw}. */
    private static Runnable ownerAwareIncrementUnderWriteLock(AtomicityValidator validator, Box box,
                                                              java.util.concurrent.locks.ReentrantReadWriteLock rw) {
        return () -> {
            rw.writeLock().lock();
            HeldLocks.acquired(rw, false);
            try {
                validator.recordFieldAccessOn(box, "Box.value", box.value, false);
                box.value++;
                validator.recordFieldAccessOn(box, "Box.value", box.value, true);
            } finally {
                HeldLocks.released(rw, false);
                rw.writeLock().unlock();
            }
        };
    }

    @Test
    void readsUnderTheReadLockBesideAWriterUnderTheWriteLockAreGuarded() throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        Box shared = new Box();
        var rw = new java.util.concurrent.locks.ReentrantReadWriteLock();
        validator.markInvocationStart();
        onThreads(ownerAwareReadsUnderReadLock(validator, shared, rw),
                ownerAwareIncrementUnderWriteLock(validator, shared, rw),
                ownerAwareReadsUnderReadLock(validator, shared, rw));

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertFalse(report.hasIssues(),
                "every read held the read lock and the write held the write lock of one "
                        + "ReentrantReadWriteLock, the textbook idiom: a read lock keeps writers "
                        + "out, so it guards a read (#1358). Got " + report);
    }

    @Test
    void readsWithNoLockBesideAWriterUnderTheWriteLockStillFire() throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        Box shared = new Box();
        var rw = new java.util.concurrent.locks.ReentrantReadWriteLock();
        validator.markInvocationStart();
        onThreads(() -> {
                    validator.recordFieldAccessOn(shared, "Box.value", shared.value, false);
                    validator.recordFieldAccessOn(shared, "Box.value", shared.value, false);
                },
                ownerAwareIncrementUnderWriteLock(validator, shared, rw));

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertTrue(report.hasIssues(),
                "the reader held no lock, so the write lock kept nothing out of its way: " + report);
    }

    @Test
    void twoConfinedObjectsWithTheSameFieldAreNotOneHistory() throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        onThreads(ownerAwareIncrementUnguarded(validator, new Box()),
                ownerAwareIncrementUnguarded(validator, new Box()));

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertFalse(report.hasIssues(),
                "each thread touched only its own Box, and recordFieldAccessOn named it: two "
                        + "confined objects sharing a field name share no state (#750). Got "
                        + report);
    }

    @Test
    void oneObjectTwoThreadsNoLockStillFiresOnTheOwnerAwarePath() throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        Box shared = new Box();
        validator.markInvocationStart();
        onThreads(ownerAwareIncrementUnguarded(validator, shared),
                ownerAwareIncrementUnguarded(validator, shared));

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertTrue(report.unsafeFieldAccesses.stream().anyMatch(s -> s.startsWith("Box.value")),
                "two threads incrementing one Box with no lock is the lost update itself; if this "
                        + "goes silent, grouping by owner has split one object apart. Got "
                        + report.unsafeFieldAccesses);
    }

    @Test
    void aDifferentLockInEachRoundIsNotInconsistentLocking() throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        Box box = new Box();
        for (Object lock : new Object[] {new Object(), new Object()}) {
            validator.markInvocationStart();
            onThreads(ownerAwareIncrementUnder(validator, box, lock),
                    ownerAwareIncrementUnder(validator, box, lock),
                    fingerprintedIncrementUnder(validator, lock),
                    fingerprintedIncrementUnder(validator, lock));
        }

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertFalse(report.hasIssues(),
                "each round held one lock at every access, for both lock models: " + report);
    }

    @Test
    void twoLocksInOneRoundStillFire() throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        Box box = new Box();
        validator.markInvocationStart();
        onThreads(ownerAwareIncrementUnder(validator, box, new Object()),
                ownerAwareIncrementUnder(validator, box, new Object()),
                fingerprintedIncrementUnder(validator, new Object()),
                fingerprintedIncrementUnder(validator, new Object()));

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertTrue(report.unsafeFieldAccesses.stream().anyMatch(s -> s.startsWith("Box.value")),
                "owner-aware: two locks in one round exclude nothing; got " + report.unsafeFieldAccesses);
        assertTrue(report.unsafeFieldAccesses.stream().anyMatch(s -> s.startsWith("Box.count")),
                "fingerprinted: two locks in one round exclude nothing; got " + report.unsafeFieldAccesses);
    }

    /**
     * One round of double-checked locking on a volatile field: both threads read with no lock,
     * then write, thread 101 under {@code firstWriteLock} and thread 202 under
     * {@code secondWriteLock}. Fingerprints are synthetic, as in {@code SafePublicationRuleTest}.
     */
    private static void doubleCheckedRound(AtomicityValidator validator, long firstWriteLock,
                                           long secondWriteLock) {
        validator.markInvocationStart();
        validator.recordFieldAccessUnderLocks("Holder.instance", null, false, 101L, 0L, true);
        validator.recordFieldAccessUnderLocks("Holder.instance", null, false, 202L, 0L, true);
        validator.recordFieldAccessUnderLocks("Holder.instance", null, true, 101L, firstWriteLock, true);
        validator.recordFieldAccessUnderLocks("Holder.instance", null, true, 202L, secondWriteLock, true);
    }

    @Test
    void doubleCheckedLockingWithADifferentWriteLockEachRoundIsSafePublication() {
        AtomicityValidator validator = new AtomicityValidator();
        doubleCheckedRound(validator, 4242L, 4242L);
        doubleCheckedRound(validator, 4343L, 4343L);

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertTrue(report.unsafeFieldAccesses.isEmpty(),
                "every write of each round held that round's lock, so each round is correct "
                        + "double-checked locking; a run-wide write intersection empties only "
                        + "because the harness-ordered rounds used different locks (#749). Got "
                        + report.unsafeFieldAccesses);
    }

    @Test
    void doubleCheckedLockingWithTwoWriteLocksInOneRoundStillFires() {
        AtomicityValidator validator = new AtomicityValidator();
        doubleCheckedRound(validator, 4242L, 4242L);
        doubleCheckedRound(validator, 4242L, 4343L);

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertFalse(report.unsafeFieldAccesses.isEmpty(),
                "two writes in one round under two different locks exclude nothing: the volatile "
                        + "field was mutated unserialised, which is not safe publication. If this "
                        + "goes silent the per-round write lockset is excusing without looking.");
    }

    /** One agent-fed access to a plain field of instance 91, as the telemetry drain replays it. */
    private static void thresholdAccess(AtomicityValidator validator, boolean write, long thread,
                                        long fingerprint) {
        validator.recordFieldAccessUnderLocks("Segment.resizeThreshold", null, write, thread,
                fingerprint, 0, 0, false, Integer.MIN_VALUE, 91);
    }

    /**
     * One round of the confirmed-hint idiom (#311) on a plain field: each thread reads with no
     * lock, re-reads under its write lock, then writes under it, thread 101 under
     * {@code firstWriteLock} and thread 202 under {@code secondWriteLock}.
     */
    private static void confirmedHintRound(AtomicityValidator validator, long firstWriteLock,
                                           long secondWriteLock) {
        validator.markInvocationStart();
        for (long[] step : new long[][] {{101L, firstWriteLock}, {202L, secondWriteLock}}) {
            thresholdAccess(validator, false, step[0], 0L);
            thresholdAccess(validator, false, step[0], step[1]);
            thresholdAccess(validator, true, step[0], step[1]);
        }
    }

    /**
     * Two threads each read the field with no lock and then write it under a lock, {@code reads}
     * times; with {@code confirm}, each ends with one read under that lock (#1865). The writes keep
     * the reads apart, so none is folded into a run of repeated reads.
     */
    private static AtomicityValidator.AtomicityReport manyHints(int reads, boolean confirm) {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        for (long thread : new long[] {101L, 202L}) {
            for (int i = 0; i < reads; i++) {
                thresholdAccess(validator, false, thread, 0L);
                thresholdAccess(validator, true, thread, 4242L);
            }
            if (confirm) {
                thresholdAccess(validator, false, thread, 4242L);
            }
        }
        return assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), validator::analyzeAtomicity,
                "every unlocked read used to scan the rest of the history for a confirming read, "
                        + "so the analysis took time in reads times history: 420 s after a run's "
                        + "budget on Cojen Tupl (#1865)");
    }

    @Test
    void manyUnconfirmedHintsAreJudgedQuickly() {
        assertFalse(manyHints(40_000, false).unsafeFieldAccesses.isEmpty(),
                "no read was ever re-read under the write lock, so the hints decided alone");
    }

    @Test
    void manyHintsConfirmedAtTheEndAreStillExcused() {
        AtomicityValidator.AtomicityReport report = manyHints(40_000, true);
        assertTrue(report.unsafeFieldAccesses.isEmpty(),
                "each thread re-read the field under the write lock after its hints: " + report.unsafeFieldAccesses);
    }

    /**
     * Two threads each write the field once, as the agent reports them when no lock call it wove
     * was taken around the write, and return what the report says about the stores (#1866).
     */
    private static Set<String> blindWrites(AtomicityValidator validator) {
        validator.markInvocationStart();
        thresholdAccess(validator, true, 101L, 0L);
        thresholdAccess(validator, true, 202L, 0L);
        return validator.analyzeAtomicity().unorderedWrites;
    }

    @Test
    void writesSeenWithoutLockWeavingSayTheLocksWereNotSeen() {
        Set<String> findings = blindWrites(new AtomicityValidator(() -> true));
        assertFalse(findings.isEmpty(), "two unordered writes are still reported");
        assertTrue(findings.stream().allMatch(f -> f.contains("collections=true")),
                "without collections=true the agent never sees a ReentrantLock taken, so the finding "
                        + "must say so instead of claiming there was no lock: " + findings);
    }

    @Test
    void writesSeenWithLockWeavingClaimNoLockPlainly() {
        Set<String> findings = blindWrites(new AtomicityValidator(() -> false));
        assertFalse(findings.isEmpty(), "two unordered writes are reported");
        assertTrue(findings.stream().noneMatch(f -> f.contains("collections=true")),
                "with lock calls woven, no lock means no lock: " + findings);
    }

    @Test
    void confirmedHintWithADifferentWriteLockEachRoundIsExcused() {
        AtomicityValidator validator = new AtomicityValidator();
        confirmedHintRound(validator, 4242L, 4242L);
        confirmedHintRound(validator, 4343L, 4343L);

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertTrue(report.unsafeFieldAccesses.isEmpty(),
                "every write of each round held that round's lock and every unlocked read was "
                        + "re-read under it before the write, so each round is the confirmed-hint "
                        + "idiom; a run-wide write intersection empties only because the "
                        + "harness-ordered rounds used different locks (#781). Got "
                        + report.unsafeFieldAccesses);
    }

    @Test
    void confirmedHintWithTwoWriteLocksInOneRoundStillFires() {
        AtomicityValidator validator = new AtomicityValidator();
        confirmedHintRound(validator, 4242L, 4242L);
        confirmedHintRound(validator, 4242L, 4343L);

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertFalse(report.unsafeFieldAccesses.isEmpty(),
                "two writes in one round under two different locks exclude nothing, so a re-read "
                        + "under either confirms nothing. If this goes silent the per-round write "
                        + "lockset is excusing without looking.");
    }

    /**
     * A disabled detector records nothing, including the per-instance bookkeeping the agent-fed
     * overload did in {@code noteGuard} before reaching the {@code enabled} check (#1361). The
     * volatile mark is the part a later analysis can see: it is what excuses double-checked
     * locking, so a plain field must stay plain when its only volatile access came while disabled.
     */
    @Test
    void disabledAgentFedAccessLeavesNoGuardState() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.disable();
        validator.recordFieldAccessUnderLocks("Segment.resizeThreshold", null, true, 303L, 4242L,
                0, 0, true, Integer.MIN_VALUE, 91);
        validator.enable();

        validator.markInvocationStart();
        for (long thread : new long[] {101L, 202L}) {
            thresholdAccess(validator, false, thread, 0L);
        }
        for (long thread : new long[] {101L, 202L}) {
            thresholdAccess(validator, true, thread, 4242L);
        }

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertFalse(report.unsafeFieldAccesses.isEmpty(),
                "double-checked locking on a plain field is a finding; a volatile mark left by an "
                        + "access recorded while disabled excused it");
    }

    /**
     * The volatile overload marked the field volatile before reaching the {@code enabled}
     * check (#1361), and that mark is what excuses double-checked locking. A plain field must
     * stay plain when the only volatile access was recorded while disabled.
     */
    @Test
    void disabledVolatileAccessDoesNotMarkTheFieldVolatile() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.disable();
        validator.recordFieldAccessUnderLocks("Holder.instance", null, true, 303L, 4242L, true);
        validator.enable();

        validator.markInvocationStart();
        validator.recordFieldAccessUnderLocks("Holder.instance", null, false, 101L, 0L, false);
        validator.recordFieldAccessUnderLocks("Holder.instance", null, false, 202L, 0L, false);
        validator.recordFieldAccessUnderLocks("Holder.instance", null, true, 101L, 4242L, false);
        validator.recordFieldAccessUnderLocks("Holder.instance", null, true, 202L, 4242L, false);

        AtomicityValidator.AtomicityReport report = validator.analyzeAtomicity();
        assertFalse(report.unsafeFieldAccesses.isEmpty(),
                "double-checked locking on a plain field is a finding; a volatile mark left by an "
                        + "access recorded while disabled excused it");
    }

    /**
     * A body that builds many small objects, a parallel stream over a list of them or a
     * {@code ConcurrentHashMap.forEach}, leaves one field with tens of thousands of receivers.
     * The per-instance excuses each walked the field's whole history for every receiver, so the
     * analysis of 60,000 confined objects took minutes of CPU after a run that had long finished,
     * past any {@code timeoutMs}, with nothing to report at the end of it.
     */
    @Test
    void analysisTimeGrowsWithTheRecordsNotWithRecordsTimesReceivers() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        int receivers = 60_000;
        Box[] boxes = new Box[receivers];
        for (int i = 0; i < receivers; i++) {
            boxes[i] = new Box();
            ownerAwareIncrementUnguarded(validator, boxes[i]).run();
        }

        AtomicityValidator.AtomicityReport report = assertTimeoutPreemptively(
                java.time.Duration.ofSeconds(20), validator::analyzeAtomicity,
                "analysing " + receivers + " objects one thread each touched twice should take "
                        + "milliseconds; a per-receiver walk of the whole history takes minutes");

        assertFalse(report.hasIssues(), "one thread touched every object, so nothing is raced");
        assertEquals(receivers, boxes.length);
    }

    // ---- arrays=true drops elements past index 255; the report says how many (#1262) ----

    @Test
    void aReportWithFindingsSaysHowManyLockAcquisitionsAFullLocksetDropped() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.detectCheckThenActViolation("flag", "A", "B", true);
        validator.noteLocksetOverflows(3);

        String text = validator.analyzeAtomicity().toString();

        assertTrue(text.contains("Caveat: 3 lock acquisitions past the 64 holds a thread's lockset keeps"
                        + " were not recorded"),
                "a race the report names may be a lost guard when a lockset overflowed (#2065): " + text);
    }

    @Test
    void aReportWithFindingsSaysHowManyArrayAccessesWentUnchecked() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.detectCheckThenActViolation("flag", "A", "B", true);
        validator.noteUntrackedArrayAccesses(44, 256);

        String text = validator.analyzeAtomicity().toString();

        assertTrue(text.contains("44 accesses to array elements past the first 256 were not checked"),
                "a reader of a report about array elements must know some were never looked at: " + text);
    }

    @Test
    void noUntrackedArrayAccessesAddsNoLine() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.detectCheckThenActViolation("flag", "A", "B", true);

        assertFalse(validator.analyzeAtomicity().toString().contains("array elements past"),
                "with nothing dropped there is nothing to say");
    }

    /**
     * Two workers update {@code box.value} under its own monitor, naming the owner; then the
     * caller, after joining them or not as the model sees it, reads it with no lock.
     */
    private static boolean lockedWorkersThenCallerReadReported(boolean joined) throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        Box box = new Box();
        Thread[] workers = {
            new Thread(ownerAwareIncrementUnder(validator, box, box), "worker-0"),
            new Thread(ownerAwareIncrementUnder(validator, box, box), "worker-1"),
        };
        for (Thread worker : workers) {
            worker.start();
        }
        for (Thread worker : workers) {
            worker.join();
            if (joined) {
                HappensBefore.join(worker); // what a woven Thread.join records
            }
        }
        validator.recordFieldAccessOn(box, "Box.value", box.value, false);
        return validator.analyzeAtomicity().hasIssues();
    }

    /**
     * #1500: the workers' accesses share the monitor and the caller's read is ordered after both by
     * the join, so no pair conflicts uncovered. The owner-aware path records the locks it probed
     * apart from the fingerprint, and the pairwise excuse read only the fingerprint, which that path
     * leaves unmodelled, so it gave up and the read was reported.
     */
    @Test
    void ownerAwareLockedWritesThenAJoinedUnlockedReadAreNotReported() throws InterruptedException {
        assertFalse(lockedWorkersThenCallerReadReported(true),
                "every conflicting pair is covered by the monitor or by the join");
    }

    @Test
    void ownerAwareLockedWritesThenAnUnjoinedUnlockedReadAreReported() throws InterruptedException {
        assertTrue(lockedWorkersThenCallerReadReported(false),
                "with no join edge the unlocked read is ordered after neither worker's write");
    }

    private static void agentAccess(AtomicityValidator validator, Object owner, String field,
                                    boolean write, long thread) {
        validator.recordFieldAccessUnderLocks(field, null, write, thread, 0L, 0, 0, false,
                Integer.MIN_VALUE, System.identityHashCode(owner), 0, owner, null, 0L);
    }

    /** One thread builds {@code node}, a second reads it, and the next round's threads read it again. */
    private static void builtThenHandedOver(AtomicityValidator validator, Object node) {
        agentAccess(validator, node, "Node.next", true, 101L);
        agentAccess(validator, node, "Node.next", false, 202L);
        validator.markInvocationStart();
        agentAccess(validator, node, "Node.next", false, 202L);
        agentAccess(validator, node, "Node.next", false, 303L);
    }

    /** Two threads read another field of {@code other}, which ends its construction. */
    private static void sharedBefore(AtomicityValidator validator, Object other) {
        agentAccess(validator, other, "Node.value", false, 101L);
        agentAccess(validator, other, "Node.value", false, 202L);
    }

    /**
     * #2127: whether an object is still under construction was kept per identity hash, so a fresh
     * node whose hash equals that of an object two threads already share was never seen as under
     * construction, and the builder's own write read as racing the first reader.
     */
    @Test
    void aFreshObjectIsUnderConstructionWhateverASharedOneWithItsHashHasSeen() {
        java.util.List<Object> colliding = IdentityCollisions.pair(Object::new);
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        sharedBefore(validator, colliding.get(0));
        builtThenHandedOver(validator, colliding.get(1));
        assertFalse(validator.analyzeAtomicity().hasIssues(),
                "the other object's readers say nothing about this one's construction");
    }

    @Test
    void theSameHandOverIsSilentWithoutACollision() {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        sharedBefore(validator, new Object());
        builtThenHandedOver(validator, new Object());
        assertFalse(validator.analyzeAtomicity().hasIssues(), "the control: only the hash differs");
    }

    /** A take names only the hash, so it must still give a colliding object to its taker. */
    @Test
    void aTakeStillHandsOverAnObjectWhoseHashCollides() {
        assertFalse(takenFromItsBuilder(new Object(), new Object()), "the control: no collision");
        java.util.List<Object> colliding = IdentityCollisions.pair(Object::new);
        assertFalse(takenFromItsBuilder(colliding.get(0), colliding.get(1)),
                "each write was made by the thread that owned the node then");
    }

    /** {@return whether a node written by its builder and then by its taker is reported} */
    private static boolean takenFromItsBuilder(Object other, Object node) {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        sharedBefore(validator, other);
        agentAccess(validator, node, "Node.next", true, 101L);
        validator.recordOwnershipTaken(System.identityHashCode(node), 202L);
        agentAccess(validator, node, "Node.next", true, 202L);
        return validator.analyzeAtomicity().hasIssues();
    }

    @Test
    void aSharedObjectIsStillReportedWhenItsHashCollides() {
        java.util.List<Object> colliding = IdentityCollisions.pair(Object::new);
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        sharedBefore(validator, colliding.get(0));
        builtThenHandedOver(validator, colliding.get(1));
        agentAccess(validator, colliding.get(1), "Node.next", true, 202L);
        assertTrue(validator.analyzeAtomicity().hasIssues(),
                "a write after the hand-over races the other thread's read, collision or not");
    }

    /** What the agent sends for an access to a field its method caches a computed value in (#1252). */
    private static final int SINGLE_CHECK_CACHE = Integer.MIN_VALUE + 1;

    private static void cacheAccess(AtomicityValidator validator, Object owner, boolean write, long threadId,
                                    int value) {
        validator.recordFieldAccessUnderLocks("Name.hash", null, write, threadId, 0L, 0, 0, false,
                SINGLE_CHECK_CACHE, System.identityHashCode(owner), write ? value : 0, owner, null, 0L);
    }

    /** Two threads that both missed: {@code 101} cached {@code 7}, {@code 202} cached {@code second}. */
    private static AtomicityValidator bothMissedAndCached(Object owner, int second) {
        AtomicityValidator validator = new AtomicityValidator();
        validator.markInvocationStart();
        cacheAccess(validator, owner, false, 101L, 0);
        cacheAccess(validator, owner, false, 202L, 0);
        cacheAccess(validator, owner, true, 101L, 7);
        cacheAccess(validator, owner, true, 202L, second);
        return validator;
    }

    @Test
    void threadsThatCacheTheSameComputedValueLoseNothing() {
        AtomicityValidator validator = bothMissedAndCached(new Object(), 7);
        assertFalse(validator.analyzeAtomicity().hasIssues(), "the lost store held the value that stayed");
        assertEquals(java.util.Map.of("sameComputedValue", 1), validator.verdictCounts("Name.hash"));
    }

    @Test
    void threadsThatCacheDifferentValuesAreReported() {
        assertTrue(bothMissedAndCached(new Object(), 8).analyzeAtomicity().hasIssues(),
                "the callers hold different answers for good");
    }

    @Test
    void oneAccessOutsideTheCachingMethodEndsTheExcuse() {
        Object owner = new Object();
        AtomicityValidator validator = bothMissedAndCached(owner, 7);
        agentAccess(validator, owner, "Name.hash", false, 303L);
        assertTrue(validator.analyzeAtomicity().hasIssues(), "a plain getter can return 0 after the store");
    }

    @Test
    void anAccessWithNoLockInformationEndsTheExcuse() {
        Object owner = new Object();
        AtomicityValidator validator = bothMissedAndCached(owner, 7);
        validator.recordFieldAccessOn(owner, "Name.hash", 9, true);
        cacheAccess(validator, owner, true, 202L, 7);
        assertTrue(validator.analyzeAtomicity().hasIssues(), "a store the weaver did not mark is no cache fill");
    }
}
