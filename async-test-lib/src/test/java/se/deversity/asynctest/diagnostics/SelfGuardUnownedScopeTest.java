package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Opted in with {@code -Dasynctest.attributeUnownedThreads=true}, a thread no run owns reads the
 * scope of the run that takes such threads, and so that run's round, while the run is alone (#2253).
 */
class SelfGuardUnownedScopeTest {

    private static SelfGuard.Scope scopeOnAStranger() throws InterruptedException {
        AtomicReference<SelfGuard.Scope> seen = new AtomicReference<>();
        Thread stranger = new Thread(() -> seen.set(SelfGuard.Scope.current()));
        stranger.start();
        stranger.join();
        return seen.get();
    }

    @Test
    void aStrangerReadsTheScopeOfTheRunThatTakesStrangersOnlyWhileItIsAlone() throws InterruptedException {
        SelfGuard.Scope scope = new SelfGuard.Scope();
        AtomicBoolean alone = new AtomicBoolean(true);
        assertNull(scopeOnAStranger(), "nothing opted in");
        SelfGuard.Scope.attributeUnowned(scope, alone::get, Thread.currentThread().threadId());
        try {
            assertSame(scope, scopeOnAStranger(), "opted in and alone");
            assertNull(SelfGuard.Scope.current(), "the runner's own thread is never a stranger");
            alone.set(false);
            assertNull(scopeOnAStranger(), "another run overlapped");
        } finally {
            SelfGuard.Scope.attributeUnowned(scope, null, Thread.currentThread().threadId());
        }
        assertNull(scopeOnAStranger(), "stopped at the run's end");
    }

    @Test
    void anEarlierRunsEndLeavesTheLaterRunsRegistration() throws InterruptedException {
        SelfGuard.Scope earlier = new SelfGuard.Scope();
        SelfGuard.Scope later = new SelfGuard.Scope();
        SelfGuard.Scope.attributeUnowned(earlier, () -> true, -1);
        SelfGuard.Scope.attributeUnowned(later, () -> true, -1);
        try {
            SelfGuard.Scope.attributeUnowned(earlier, null, -1);
            assertSame(later, scopeOnAStranger());
        } finally {
            SelfGuard.Scope.attributeUnowned(later, null, -1);
        }
    }
}
