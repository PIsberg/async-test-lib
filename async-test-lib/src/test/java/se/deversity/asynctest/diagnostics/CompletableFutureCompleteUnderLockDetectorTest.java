package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.StampedLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A future completed with a lock held, what its dependents do under it, and the completions that hold nothing (#2327). */
class CompletableFutureCompleteUnderLockDetectorTest {

    private final CompletableFutureCompleteUnderLockDetector detector = new CompletableFutureCompleteUnderLockDetector();
    private final Object desk = new Object();
    private final ReentrantLock audit = new ReentrantLock();

    private List<Violation> findings() {
        return detector.analyze().structuredViolations;
    }

    private Violation theFinding() {
        assertEquals(1, findings().size(), findings()::toString);
        return findings().get(0);
    }

    /** Completes under {@code lock}, which the caller holds or not, with one dependent that does {@code work}. */
    private void complete(Object lock, Runnable work) {
        detector.enterComplete(lock);
        try {
            detector.enterDependent("audit");
            try {
                work.run();
            } finally {
                detector.exitDependent();
            }
        } finally {
            detector.exitComplete();
        }
    }

    private void takeAudit() {
        audit.lock();
        try {
            detector.recordLockAcquired(audit);
        } finally {
            audit.unlock();
        }
    }

    @Test
    void aDependentThatTakesAnotherLockIsReported() {
        synchronized (desk) {
            complete(desk, this::takeAudit);
        }

        Violation v = theFinding();
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertEquals("externalLock", v.attributes().get("issue"));
        assertEquals("audit", v.attributes().get("dependent"));
        assertTrue(String.valueOf(v.attributes().get("did")).startsWith("a ReentrantLock at "
                + "CompletableFutureCompleteUnderLockDetectorTest.takeAudit"), v::toString);
        assertTrue(String.valueOf(v.attributes().get("location")).startsWith(
                "CompletableFutureCompleteUnderLockDetectorTest.complete("), v::toString);
        assertTrue(detector.analyze().toString().contains("release the lock, then call complete"), "the report names the fix");
    }

    @Test
    void aDependentThatBlocksIsReported() {
        synchronized (desk) {
            complete(desk, () -> detector.recordBlocking("HttpClient.send"));
        }

        assertEquals("blockingCall", theFinding().attributes().get("issue"));
        assertTrue(String.valueOf(theFinding().attributes().get("did")).startsWith("HttpClient.send at "), findings()::toString);
    }

    @Test
    void aDependentThatTakesTheHeldLockAgainIsReported() {
        audit.lock();
        try {
            complete(audit, this::takeAudit);
        } finally {
            audit.unlock();
        }

        assertEquals("reentry", theFinding().attributes().get("issue"));
    }

    @Test
    void aLockTheThreadHeldFurtherOutIsTakenAgainToo() {
        synchronized (desk) {
            HeldLocks.acquired(desk);
            audit.lock();
            HeldLocks.acquired(audit);
            try {
                CompletableFutureCompleteUnderLockDetector.Completing now = detector.completing("complete");
                CompletableFutureCompleteUnderLockDetector.dependentStarts("audit", String.class);
                synchronized (desk) {
                    HeldLocks.acquired(desk);
                    HeldLocks.released(desk);
                }
                CompletableFutureCompleteUnderLockDetector.dependentEnds();
                now.end();
            } finally {
                HeldLocks.released(audit);
                audit.unlock();
                HeldLocks.released(desk);
            }
        }

        assertEquals("reentry", theFinding().attributes().get("issue"));
    }

    @Test
    void aDependentThatDoesNothingOfTheSortIsAMediumFinding() {
        synchronized (desk) {
            complete(desk, () -> { });
        }

        assertEquals(IssueSeverity.MEDIUM, theFinding().severity());
        assertEquals("dependentUnderLock", theFinding().attributes().get("issue"));
        assertFalse(theFinding().attributes().containsKey("did"), findings()::toString);
    }

    @Test
    void aCompletionAfterTheLockWasReleasedIsSilent() {
        audit.lock();
        audit.unlock();
        complete(audit, () -> detector.recordBlocking("HttpClient.send"));
        complete(desk, this::takeAudit);
        complete(null, this::takeAudit);

        assertTrue(findings().isEmpty(), findings()::toString);
        assertFalse(detector.analyze().toString().isBlank());
    }

    @Test
    void aFutureNobodyFollowsIsSilent() {
        synchronized (desk) {
            detector.enterComplete(desk);
            detector.exitComplete();
        }

        assertFalse(detector.analyze().hasIssues());
    }

    @Test
    void whatRunsBesideTheDependentIsSilent() {
        synchronized (desk) {
            detector.enterComplete(desk);
            takeAudit();
            detector.recordBlocking("Thread.sleep");
            detector.exitComplete();
            takeAudit();
            detector.enterDependent("audit");
            detector.exitDependent();
        }

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aReadWriteLockCanBeAskedAndAStampedLockCannot() {
        ReentrantReadWriteLock both = new ReentrantReadWriteLock();
        both.readLock().lock();
        complete(both, () -> { });
        both.readLock().unlock();
        assertEquals(1, findings().size(), findings()::toString);

        var stamped = new StampedLock().asWriteLock();
        stamped.lock();
        complete(stamped, () -> { });
        stamped.unlock();
        assertEquals(1, findings().size(), findings()::toString);
    }

    @Test
    void oneLockMadePerRoundIsOneFinding() {
        for (int round = 0; round < 3; round++) {
            Object perRound = new Object();
            synchronized (perRound) {
                complete(perRound, this::takeAudit);
            }
        }

        assertEquals(3L, theFinding().attributes().get("calls"));
        assertEquals(3, theFinding().attributes().get("locks"));
        assertEquals("3 locks", theFinding().attributes().get("lock"));
    }

    @Test
    void aDependentIsReportedOnceForEachThingItDoes() {
        synchronized (desk) {
            complete(desk, () -> {
                for (int i = 0; i < 100; i++) {
                    takeAudit();
                    detector.recordBlocking("Thread.sleep");
                }
            });
        }

        assertEquals(List.of("blockingCall", "externalLock"),
                findings().stream().map(v -> v.attributes().get("issue")).sorted().toList());
        assertTrue(findings().stream().allMatch(v -> v.attributes().get("calls").equals(1L)), findings()::toString);
    }

    @Test
    void aCompletionInsideADependentIsJudgedOnItsOwn() {
        synchronized (desk) {
            complete(desk, () -> {
                audit.lock();
                try {
                    complete(audit, () -> detector.recordBlocking("Thread.sleep"));
                } finally {
                    audit.unlock();
                }
                detector.recordBlocking("Object.wait");
            });
        }

        assertEquals(2, findings().size(), findings()::toString);
        assertTrue(findings().toString().contains("Thread.sleep"), findings()::toString);
        assertTrue(findings().toString().contains("Object.wait"), findings()::toString);
    }

    @Test
    void aCompletionAThrowLeftOpenIsForgotten() {
        synchronized (desk) {
            detector.enterComplete(desk); // and no exitComplete
        }
        detector.enterDependent("audit");
        takeAudit();
        detector.exitDependent();
        assertTrue(findings().isEmpty(), findings()::toString);

        synchronized (audit) {
            complete(audit, () -> { });
            detector.exitDependent();
        }
        assertFalse(CompletableFutureCompleteUnderLockDetector.completesUnderLock(), "the stale one went with it");
    }

    @Test
    void theStandInForAMapsBinIsNoLock() {
        synchronized (desk) {
            HeldLocks.acquired(desk);
            CompletableFutureCompleteUnderLockDetector.Completing now = detector.completing("complete");
            CompletableFutureCompleteUnderLockDetector.dependentStarts("audit", String.class);
            Object bin = new Object();
            HeldLocks.acquired(bin);
            HeldLocks.released(bin);
            CompletableFutureCompleteUnderLockDetector.dependentEnds();
            now.end();
            HeldLocks.released(desk);
        }

        assertEquals("dependentUnderLock", theFinding().attributes().get("issue"));
    }

    @Test
    void aWovenCompletionUnderNoLockIsNotWatched() {
        assertEquals(null, detector.completing("complete"));
        assertFalse(CompletableFutureCompleteUnderLockDetector.completesUnderLock());
    }

    @Test
    void nullsAreIgnored() {
        synchronized (desk) {
            detector.enterComplete(desk);
            detector.enterDependent(null);
            detector.recordLockAcquired(null);
            detector.recordBlocking(null);
            detector.exitDependent();
            detector.exitComplete();
        }
        detector.exitComplete();

        assertEquals("a dependent", theFinding().attributes().get("dependent"));
        assertEquals(IssueSeverity.MEDIUM, theFinding().severity());
    }
}
