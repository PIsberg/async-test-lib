package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AlienCallUnderLockDetectorTest {

    private static List<Object> issues(AlienCallUnderLockDetector d) {
        return d.analyze().structuredViolations.stream().map(v -> v.attributes().get("issue")).toList();
    }

    // ---- The agent's frames (#2184) ----

    @Test
    void aWovenLockTakenInsideAWovenFrameUnderTheLockFires() {
        var d = new AlienCallUnderLockDetector();
        Object owner = new Object();
        Object audit = new Object();
        synchronized (owner) {
            d.enterWovenCallback(owner, "Consumer.accept");
            try {
                synchronized (audit) {
                    AlienCallUnderLockDetector.wovenLockAcquired(audit);
                }
            } finally {
                d.exitWovenCallback();
            }
        }
        assertEquals(List.of("externalLock"), issues(d), () -> d.analyze().toString());
        assertEquals("Consumer.accept", d.analyze().structuredViolations.get(0).attributes().get("callback"));
    }

    @Test
    void aWovenBlockingCallInsideAWovenFrameUnderTheLockFires() {
        var d = new AlienCallUnderLockDetector();
        ReentrantLock owner = new ReentrantLock();
        owner.lock();
        try {
            d.enterWovenCallback(owner, "Runnable.run");
            AlienCallUnderLockDetector.wovenBlocking("Future.get");
            d.exitWovenCallback();
        } finally {
            owner.unlock();
        }
        assertEquals(List.of("blockingCall"), issues(d), () -> d.analyze().toString());
    }

    @Test
    void wovenEventsReachOnlyAFrameTheAgentOpened() {
        var d = new AlienCallUnderLockDetector();
        Object owner = new Object();
        Object audit = new Object();
        synchronized (owner) {
            // a bracket the code placed by hand records its own events; the woven ones would count twice
            d.enterCallback(owner, "listener");
            AlienCallUnderLockDetector.wovenLockAcquired(audit);
            AlienCallUnderLockDetector.wovenBlocking("Thread.sleep");
            d.exitCallback();
        }
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void wovenEventsAfterTheFrameClosedOrOnAnotherThreadAreIgnored() throws InterruptedException {
        var d = new AlienCallUnderLockDetector();
        Object owner = new Object();
        synchronized (owner) {
            d.enterWovenCallback(owner, "Supplier.get");
            Thread other = new Thread(() -> AlienCallUnderLockDetector.wovenBlocking("Thread.sleep"));
            other.start();
            other.join();
            d.exitWovenCallback();
            AlienCallUnderLockDetector.wovenLockAcquired(new Object());
        }
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void cleanWhenNothingRecorded() {
        var d = new AlienCallUnderLockDetector();
        assertFalse(d.analyze().hasIssues());
        assertTrue(d.analyze().toString().contains("clean"));
    }

    @Test
    void externalLockUnderAMonitorFires() {
        var d = new AlienCallUnderLockDetector();
        Object owner = new Object();
        Object audit = new Object();
        synchronized (owner) {
            d.enterCallback(owner, "listener");
            synchronized (audit) {
                d.recordLockAcquired(audit);
            }
            d.exitCallback();
        }
        var report = d.analyze();
        assertEquals(List.of("externalLock"), issues(d), report::toString);
        Map<String, Object> a = report.structuredViolations.get(0).attributes();
        assertEquals("listener", a.get("callback"));
        assertEquals(IssueSeverity.HIGH, report.structuredViolations.get(0).severity());
    }

    @Test
    void openCallIsSilent() {
        var d = new AlienCallUnderLockDetector();
        Object owner = new Object();
        Object audit = new Object();
        // the fix: the listener runs after the owner's lock is released
        d.enterCallback(owner, "listener");
        synchronized (audit) {
            d.recordLockAcquired(audit);
        }
        d.recordBlocking("Future.get");
        d.recordReentry(owner);
        d.exitCallback();
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void pureCallbackUnderTheLockIsSilent() {
        var d = new AlienCallUnderLockDetector();
        Object owner = new Object();
        synchronized (owner) {
            d.enterCallback(owner, "removeIf predicate");
            d.exitCallback();
        }
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void blockingUnderAReentrantLockFires() {
        var d = new AlienCallUnderLockDetector();
        var lock = new ReentrantLock();
        lock.lock();
        try {
            d.enterCallback(lock, "supplier");
            d.recordBlocking("CompletableFuture.join");
            d.exitCallback();
        } finally {
            lock.unlock();
        }
        assertEquals(List.of("blockingCall"), issues(d));
        assertEquals("CompletableFuture.join",
                d.analyze().structuredViolations.get(0).attributes().get("operation"));
    }

    @Test
    void reentryIntoTheOwnerFires() {
        var d = new AlienCallUnderLockDetector();
        var lock = new ReentrantReadWriteLock();
        lock.writeLock().lock();
        try {
            d.enterCallback(lock, "context supplier");
            d.recordReentry(lock);
            d.exitCallback();
        } finally {
            lock.writeLock().unlock();
        }
        assertEquals(List.of("reentry"), issues(d));
    }

    @Test
    void reacquiringTheOwnLockIsReentryNotExternal() {
        var d = new AlienCallUnderLockDetector();
        Object owner = new Object();
        synchronized (owner) {
            d.enterCallback(owner, "listener");
            d.recordLockAcquired(owner);
            d.exitCallback();
        }
        assertEquals(List.of("reentry"), issues(d));
    }

    @Test
    void eventsOutsideAnyCallbackAreIgnored() {
        var d = new AlienCallUnderLockDetector();
        Object owner = new Object();
        synchronized (owner) {
            d.recordLockAcquired(new Object());
            d.recordBlocking("get");
            d.recordReentry(owner);
        }
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void eventsAfterExitAreIgnored() {
        var d = new AlienCallUnderLockDetector();
        Object owner = new Object();
        synchronized (owner) {
            d.enterCallback(owner, "listener");
            d.exitCallback();
            d.recordBlocking("get");
        }
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void nestedFramesJudgeTheEnclosingHeldLock() {
        var d = new AlienCallUnderLockDetector();
        Object owner = new Object();
        Object other = new Object();
        synchronized (owner) {
            d.enterCallback(owner, "outer");
            d.enterCallback(other, "inner");     // other is not held: an open call inside
            d.recordBlocking("await");
            d.exitCallback();
            d.exitCallback();
        }
        var report = d.analyze();
        assertEquals(List.of("blockingCall"), issues(d));
        assertEquals("outer", report.structuredViolations.get(0).attributes().get("callback"));
    }

    @Test
    void anotherThreadsFrameDoesNotCount() throws InterruptedException {
        var d = new AlienCallUnderLockDetector();
        Object owner = new Object();
        synchronized (owner) {
            d.enterCallback(owner, "listener");
            Thread t = new Thread(() -> d.recordBlocking("get"));
            t.start();
            t.join();
            d.exitCallback();
        }
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void countsAccumulateAndAnalyzeIsIdempotent() {
        var d = new AlienCallUnderLockDetector();
        Object owner = new Object();
        for (int i = 0; i < 3; i++) {
            synchronized (owner) {
                d.enterCallback(owner, "listener");
                d.recordBlocking("get");
                d.exitCallback();
            }
        }
        var a = d.analyze();
        assertEquals(1, a.structuredViolations.size());
        assertEquals(3, a.structuredViolations.get(0).attributes().get("count"));
        assertEquals(a.violations, d.analyze().violations);
    }

    @Test
    void roundStartDropsAFrameABodyLeftOpen() {
        var d = new AlienCallUnderLockDetector();
        Object owner = new Object();
        synchronized (owner) {
            d.enterCallback(owner, "listener");   // the body threw before exitCallback
        }
        d.markInvocationStart();
        synchronized (owner) {
            d.recordBlocking("get");
        }
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void unbalancedExitAndNullsAreIgnoredAndResetClears() {
        var d = new AlienCallUnderLockDetector();
        d.exitCallback();
        d.enterCallback(null, "x");
        d.recordLockAcquired(null);
        d.recordReentry(null);
        d.recordBlocking(null);
        d.exitCallback();
        assertFalse(d.analyze().hasIssues());
        Object owner = new Object();
        synchronized (owner) {
            d.enterCallback(owner, null);
            d.recordBlocking(null);
            d.exitCallback();
        }
        assertTrue(d.analyze().hasIssues());
        d.reset();
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void aLockOnlyNamedInAFindingIsNotRetained() throws InterruptedException {
        var d = new AlienCallUnderLockDetector();
        Object owner = new Object();
        AbstractInstanceDetectorTest.assertNotRetained(o -> {
            synchronized (owner) {
                d.enterCallback(owner, "listener");
                d.recordLockAcquired(o);
                d.exitCallback();
            }
        });
        assertTrue(d.analyze().hasIssues());
    }
}
