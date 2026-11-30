package com.example.agentfixture;

/**
 * The superclass of {@link LateInheritedWaitPool}, woven after it, the order load-time weaving
 * delivers for a subclass (#1607). Never executed; the method name is unique to this fixture.
 */
public class LateInheritedWaitBase {
    /** The monitor the subclass waits on. */
    protected final Object lateLock = new Object();

    /**
     * Waits once on {@code on}, which the caller holds.
     *
     * @param on     the monitor to wait on
     * @param millis the bound on the wait
     * @throws InterruptedException if interrupted while waiting
     */
    final void waitOnLateLock(Object on, long millis) throws InterruptedException {
        on.wait(millis);
    }
}
