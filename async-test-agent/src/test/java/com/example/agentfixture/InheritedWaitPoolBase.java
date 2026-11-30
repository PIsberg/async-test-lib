package com.example.agentfixture;

/**
 * A wait helper on a superclass that the subclass calls under its own name (#1607).
 *
 * <p>Never executed. Shaped after commons-pool2's {@code BaseGenericObjectPool.wait(Object, Duration)},
 * which {@code GenericObjectPool.create} calls as {@code invokevirtual GenericObjectPool.wait}: the
 * call site names the subclass, which declares no such method. The method name is unique to this
 * fixture because the weaver's index of waiting methods is keyed by signature and lives for the JVM.
 */
public class InheritedWaitPoolBase {
    /** The monitor the subclass waits on. */
    protected final Object poolLock = new Object();

    /**
     * Waits once on {@code on}, which the caller holds.
     *
     * @param on     the monitor to wait on
     * @param millis the bound on the wait
     * @throws InterruptedException if interrupted while waiting
     */
    final void waitOnPoolLock(Object on, long millis) throws InterruptedException {
        on.wait(millis);
    }
}
