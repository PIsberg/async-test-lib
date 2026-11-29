package com.example.agentfixture;

/**
 * The superclass of {@link EarlyInheritedWaitPool}, never woven in its test: under -javaagent a
 * subclass is woven before the JVM loads its superclass, and no re-weave follows (#1607). Never
 * executed; the method name is unique to this fixture.
 */
public class EarlyInheritedWaitBase {
    /** The monitor the subclass waits on. */
    protected final Object earlyLock = new Object();

    /**
     * Waits once on {@code on}, which the caller holds.
     *
     * @param on     the monitor to wait on
     * @param millis the bound on the wait
     * @throws InterruptedException if interrupted while waiting
     */
    final void waitOnEarlyLock(Object on, long millis) throws InterruptedException {
        on.wait(millis);
    }

    /**
     * Returns without waiting, under a signature a sibling loop calls.
     *
     * @param on     unused
     * @param millis unused
     */
    final void pauseWithoutWaiting(Object on, long millis) {
        // deliberately no wait: the loop around it is a poll, not a wait loop
    }
}
