package se.deversity.asynctest;

import se.deversity.asynctest.diagnostics.BlockingCleanerActionDetector;
import se.deversity.asynctest.diagnostics.CompletableFutureCompleteUnderLockDetector;
import se.deversity.asynctest.diagnostics.ConcurrentMapBlockingComputeDetector;

import java.util.concurrent.Semaphore;

/**
 * Hands a blocking call the agent saw to the detectors that judge it by the place it is made in: on a
 * Cleaner's own thread (#2233), inside the function of a {@code ConcurrentHashMap} (#2325), or in a
 * dependent of a future that was completed under a lock (#2327).
 */
final class BlockingPlaces {

    private BlockingPlaces() { }

    /** {@return whether the call could be in such a place, so a caller can skip finding out whether it will block} */
    static boolean watched() {
        return BlockingCleanerActionDetector.anyActionRuns() || ConcurrentMapBlockingComputeDetector.anyFunctionRuns()
                || CompletableFutureCompleteUnderLockDetector.completesUnderLock();
    }

    /**
     * Takes a call that is about to wait for another thread, a remote host or a database.
     *
     * @param operation the call, for the report
     */
    static void blocking(String operation) {
        BlockingCleanerActionDetector.wovenBlocking(operation);
        ConcurrentMapBlockingComputeDetector.wovenBlocking(operation);
        CompletableFutureCompleteUnderLockDetector.wovenBlocking(operation);
    }

    /**
     * Takes a {@code Lock.lock} that is about to wait for the thread that holds the lock. A dependent
     * of a future is reported for the lock once it has it, contended or not.
     */
    static void contendedLock() {
        String operation = "Lock.lock (held by another thread)";
        BlockingCleanerActionDetector.wovenBlocking(operation);
        ConcurrentMapBlockingComputeDetector.wovenBlocking(operation);
    }

    /** Takes an acquisition about to be made, which blocks if {@code semaphore} lacks the permits for it now. */
    static void permitsWanted(Semaphore semaphore, int permits) {
        if (watched() && semaphore.availablePermits() < permits) {
            blocking("Semaphore.acquire");
        }
    }

    /**
     * Takes a read or a write of a local file, which is part of releasing one and so nothing a Cleaner
     * action does wrong.
     *
     * @param operation the call, for the report
     */
    static void fileIo(String operation) {
        ConcurrentMapBlockingComputeDetector.wovenFileIo(operation);
    }
}
