package com.example.agentfixture;

import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

/** Visitors that wait with {@code LockSupport} (#2331): inside a lock, deaf to an interrupt, and as they should. */
public final class ParkedVisitor {

    private static final long MOMENT = 1_000;

    private final ReentrantLock lock = new ReentrantLock();

    /** The bug: nobody gets into this monitor meanwhile. */
    public synchronized void waitInASynchronizedMethod() {
        LockSupport.parkNanos(MOMENT);
    }

    /** The same with a lock, in a method the owner of the lock calls. */
    public void waitWithTheLock() {
        lock.lock();
        try {
            pause();
        } finally {
            lock.unlock();
        }
    }

    private void pause() {
        LockSupport.parkNanos(this, MOMENT);
    }

    /** The other bug: an interrupted thread does not wait here any more. {@return whether it was interrupted} */
    public boolean spinOnAnInterrupt() {
        Thread.currentThread().interrupt();
        for (int i = 0; i < 10; i++) {
            LockSupport.park();
        }
        return Thread.interrupted();
    }

    /** The lock is released first. */
    public void waitAfterTheLock() {
        lock.lock();
        lock.unlock();
        LockSupport.parkNanos(this, MOMENT);
    }

    /** The interrupt is cleared in the loop and remembered. {@return whether it was interrupted} */
    public boolean waitThroughAnInterrupt() {
        Thread.currentThread().interrupt();
        boolean interrupted = false;
        for (int i = 0; i < 10; i++) {
            LockSupport.parkNanos(this, MOMENT);
            interrupted |= Thread.interrupted();
        }
        return interrupted;
    }
}
