package com.example.agentfixture;

import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Stock guarded by a {@code ReentrantLock}, with one method that synchronizes on the lock object
 * instead of locking it, and its repaired twin (#2231). It records nothing: the woven monitor entry,
 * lock calls and {@code notifyAll} are the only feed.
 */
public final class StockOnALock {

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition restocked = lock.newCondition();
    private final Object monitor = new Object();
    private int units;
    private int audits;

    /** Correct: the lock's own API. */
    public void reserve() {
        lock.lock();
        try {
            units--;
        } finally {
            lock.unlock();
        }
    }

    /** The bug: the lock's monitor, which excludes no caller of {@link #reserve()}. */
    public void restockOnTheMonitor() {
        synchronized (lock) {
            units++;
        }
    }

    /** The fix. */
    public void restock() {
        lock.lock();
        try {
            units++;
            restocked.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** Correct: a plain object's monitor guarding its own field. */
    public void audit() {
        synchronized (monitor) {
            audits++;
            monitor.notifyAll();
        }
    }

    /** The other bug: {@code notifyAll} where {@code signalAll} was meant, with only the lock held. */
    public void announceOnTheMonitor() {
        lock.lock();
        try {
            restocked.notifyAll();
        } finally {
            lock.unlock();
        }
    }
}
