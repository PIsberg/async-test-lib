package com.example.agentfixture;

/**
 * Loops around inherited helpers of {@link EarlyInheritedWaitBase}, called under this class's
 * name (#1607). Never executed.
 */
public class EarlyInheritedWaitPool extends EarlyInheritedWaitBase {
    private boolean ready;

    /**
     * A guarded wait loop through the inherited helper.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    void loopOnEarlyInheritedHelper() throws InterruptedException {
        synchronized (earlyLock) {
            while (!ready) {
                waitOnEarlyLock(earlyLock, 1);
            }
        }
    }

    /** A loop around an inherited helper that never waits: must stay unmarked. */
    void loopOnInheritedPause() {
        while (!ready) {
            pauseWithoutWaiting(earlyLock, 1);
        }
    }
}
