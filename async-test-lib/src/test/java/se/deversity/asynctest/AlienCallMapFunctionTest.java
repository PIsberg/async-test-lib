package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.AlienCallUnderLockDetector;
import se.deversity.asynctest.diagnostics.HeldLocks;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An update of a {@code ConcurrentHashMap} holds a stand-in for the lock of the key's bin, so that what its function
 * writes reads as guarded. {@code ALIEN_CALL_UNDER_LOCK} must take it neither for a lock a callback took nor for the one
 * a callback was called under.
 */
class AlienCallMapFunctionTest {

    private final Object bus = new Object();
    private final Object other = new Object();
    private final Map<Object, Object> counts = new ConcurrentHashMap<>();
    private AlienCallUnderLockDetector detector;

    @BeforeEach
    void install() {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder()
                .includes(new DetectorType[] {DetectorType.ALIEN_CALL_UNDER_LOCK}).build()));
        detector = AsyncTestContext.alienCallUnderLockDetector();
    }

    @AfterEach
    void uninstall() {
        AsyncTestContext.uninstall();
    }

    /** One whose class lies in another package, as a listener's does. */
    private static Consumer<Object> alien(Consumer<Object> listener) {
        return listener.andThen(event -> { });
    }

    private void underTheBus(Runnable body) {
        synchronized (bus) {
            HeldLocks.acquired(bus);
            try {
                body.run();
            } finally {
                HeldLocks.released(bus);
            }
        }
    }

    private void takeAnotherLock() {
        synchronized (other) {
            HeldLocks.acquired(other);
            HeldLocks.released(other);
        }
    }

    @Test
    void aListenerThatCountsInAMapTookNoLock() {
        Consumer<Object> counting = alien(event ->
                AgentCollectionHooks.mapMerge(counts, event, 1, (a, b) -> (Integer) a + (Integer) b));

        underTheBus(() -> AgentIoHooks.callbackAccept(counting, "event"));

        assertFalse(detector.analyze().hasIssues(), () -> detector.analyze().toString());
    }

    @Test
    void oneThatTakesALockIsReported() {
        Consumer<Object> locking = alien(event -> takeAnotherLock());

        underTheBus(() -> AgentIoHooks.callbackAccept(locking, "event"));

        assertTrue(detector.analyze().hasIssues());
    }

    @Test
    void oneCalledFromAMapFunctionIsStillUnderTheLockAroundTheMap() {
        Consumer<Object> locking = alien(event -> takeAnotherLock());

        underTheBus(() -> AgentCollectionHooks.mapCompute(counts, "key", (key, old) -> {
            AgentIoHooks.callbackAccept(locking, "event");
            return 1;
        }));

        assertTrue(detector.analyze().hasIssues(), "the bus is locked");
    }

    @Test
    void underTheMapAloneNoLockIsHeld() {
        Consumer<Object> locking = alien(event -> takeAnotherLock());

        AgentCollectionHooks.mapCompute(counts, "key", (key, old) -> {
            AgentIoHooks.callbackAccept(locking, "event");
            return 1;
        });

        assertFalse(detector.analyze().hasIssues(), () -> detector.analyze().toString());
    }
}
