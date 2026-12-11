package com.example.agentfixture;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A wait made while holding a lock the signaller needs first (#1972), the shape sshj's SFTP
 * reader had: it held a stream's lock while it waited for a key exchange that only the thread
 * blocked on that lock could finish. Each wait is timed, so the cycle ends in a timeout rather
 * than a hang, and no thread dump sees it.
 *
 * <p>Every waiting method sets {@link #waiting} just before its wait and returns what the wait
 * returned; the signalling methods take {@code outer} first, as the reader's peer did.
 */
public class WaitHoldingLockBean {

    private final ReentrantLock outer = new ReentrantLock();
    private final ReentrantLock signal = new ReentrantLock();
    private final Condition ready = signal.newCondition();
    private final Object monitor = new Object();
    private volatile boolean waiting;

    /** {@return whether a waiting method has reached its wait} */
    public boolean waiting() {
        return waiting;
    }

    /**
     * Awaits {@code ready} while holding {@code outer}.
     *
     * @param millis how long to wait
     * @return whether it was signalled before the time ran out
     * @throws InterruptedException if interrupted while waiting
     */
    public boolean awaitHoldingOuter(long millis) throws InterruptedException {
        outer.lock();
        try {
            signal.lock();
            try {
                waiting = true;
                return ready.await(millis, TimeUnit.MILLISECONDS);
            } finally {
                signal.unlock();
            }
        } finally {
            outer.unlock();
        }
    }

    /**
     * The twin: lets {@code outer} go before it awaits.
     *
     * @param millis how long to wait
     * @return whether it was signalled before the time ran out
     * @throws InterruptedException if interrupted while waiting
     */
    public boolean awaitAfterReleasingOuter(long millis) throws InterruptedException {
        outer.lock();
        try {
            signal.lock();
        } finally {
            outer.unlock();
        }
        try {
            waiting = true;
            return ready.await(millis, TimeUnit.MILLISECONDS);
        } finally {
            signal.unlock();
        }
    }

    /** Signals {@code ready}, taking {@code outer} first. */
    public void signalThroughOuter() {
        outer.lock();
        try {
            signal.lock();
            try {
                ready.signalAll();
            } finally {
                signal.unlock();
            }
        } finally {
            outer.unlock();
        }
    }

    /**
     * Waits on a monitor while holding {@code outer}.
     *
     * @param millis how long to wait
     * @throws InterruptedException if interrupted while waiting
     */
    public void waitOnMonitorHoldingOuter(long millis) throws InterruptedException {
        outer.lock();
        try {
            synchronized (monitor) {
                waiting = true;
                monitor.wait(millis);
            }
        } finally {
            outer.unlock();
        }
    }

    /** Notifies the monitor, taking {@code outer} first. */
    public void notifyThroughOuter() {
        outer.lock();
        try {
            synchronized (monitor) {
                monitor.notifyAll();
            }
        } finally {
            outer.unlock();
        }
    }

    /**
     * Runs the buggy pair on two threads this bean starts, as sshj's reader threads are: neither is
     * a worker of the run, and both work for it through the woven {@code Thread.start}.
     *
     * @param millis how long the waiter waits
     * @throws InterruptedException if interrupted while joining
     */
    public void onThreadsOfItsOwn(long millis) throws InterruptedException {
        Thread waiter = new Thread(() -> {
            try {
                awaitHoldingOuter(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "own-waiter");
        waiter.start();
        while (!waiting) {
            Thread.onSpinWait();
        }
        Thread.sleep(20); // the flag is set just before the wait: let the wait begin
        Thread signaller = new Thread(this::signalThroughOuter, "own-signaller");
        signaller.start();
        waiter.join();
        signaller.join();
    }
}
