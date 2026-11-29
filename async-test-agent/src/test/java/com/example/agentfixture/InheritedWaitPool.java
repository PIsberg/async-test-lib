package com.example.agentfixture;

/**
 * Calls {@link InheritedWaitPoolBase#waitOnPoolLock} under its own name (#1607). Never executed.
 */
public class InheritedWaitPool extends InheritedWaitPoolBase {
    private boolean ready;

    /**
     * A guarded wait loop through the inherited helper: must be marked.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    void loopOnInheritedHelper() throws InterruptedException {
        synchronized (poolLock) {
            while (!ready) {
                waitOnPoolLock(poolLock, 1);
            }
        }
    }

    /**
     * Waits through the inherited helper once, under an {@code if}: waits, and has no loop to mark.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    void awaitOnceThroughInherited() throws InterruptedException {
        synchronized (poolLock) {
            if (!ready) {
                waitOnPoolLock(poolLock, 1);
            }
        }
    }

    /**
     * A loop around a method of this class that waits only through the inherited helper, as
     * commons-pool2's callers loop around {@code create}: must be marked.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    void loopAroundAWaitingMethod() throws InterruptedException {
        while (!ready) {
            awaitOnceThroughInherited();
        }
    }
}
