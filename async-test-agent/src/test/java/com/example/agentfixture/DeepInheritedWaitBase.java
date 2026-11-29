package com.example.agentfixture;

/**
 * Two levels up from {@link DeepInheritedWaitPool}, and the helper waits through a method of its
 * own (#1607). Never woven in its test, never executed; the names are unique to this fixture.
 */
public class DeepInheritedWaitBase {
    /** The monitor the subclass waits on. */
    protected final Object deepLock = new Object();

    /**
     * Waits once on {@code on} through {@link #parkOnDeepLock}, which the caller holds.
     *
     * @param on     the monitor to wait on
     * @param millis the bound on the wait
     * @throws InterruptedException if interrupted while waiting
     */
    final void waitOnDeepLock(Object on, long millis) throws InterruptedException {
        parkOnDeepLock(on, millis);
    }

    private void parkOnDeepLock(Object on, long millis) throws InterruptedException {
        on.wait(millis);
    }
}
