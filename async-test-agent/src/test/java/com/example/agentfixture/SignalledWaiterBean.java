package com.example.agentfixture;

import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Correct code with three roles: one waits on a condition, one signals it, and one spins until the
 * signal was given. The signaller needs the lock the waiter lets go of while it waits.
 */
public final class SignalledWaiterBean {

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private boolean ready;
    private volatile boolean signalled;

    /** Waits, under the lock, until {@link #signal} has run. */
    public void await() throws InterruptedException {
        lock.lock();
        try {
            while (!ready) {
                changed.await();
            }
        } finally {
            lock.unlock();
        }
    }

    /** Lets the waiter go, and then the spinner. */
    public void signal() {
        lock.lock();
        try {
            ready = true;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
        signalled = true;
    }

    /** Spins until {@link #signal} has run. */
    public void spin() {
        while (!signalled) {
            Thread.onSpinWait();
        }
    }
}
