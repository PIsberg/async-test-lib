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
 * <p>Tests end a wait themselves ({@link #signalReady()}, {@link #notifyMonitor()}) once
 * {@link #outerHasQueued} says the signaller is blocked, so nothing depends on timing.
 */
public class WaitHoldingLockBean {

    private static final long DEADLINE_NANOS = 10_000_000_000L;

    private final ReentrantLock outer = new ReentrantLock();
    private final ReentrantLock signal = new ReentrantLock();
    private final Condition ready = signal.newCondition();
    private final Object monitor = new Object();

    /**
     * {@return whether {@code thread} is queued to take {@code outer}}
     *
     * @param thread the thread asked about
     */
    public boolean outerHasQueued(Thread thread) {
        return outer.hasQueuedThread(thread);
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
            return ready.await(millis, TimeUnit.MILLISECONDS);
        } finally {
            signal.unlock();
        }
    }

    /** Signals {@code ready}, taking {@code outer} first. */
    public void signalThroughOuter() {
        outer.lock();
        try {
            signalReady();
        } finally {
            outer.unlock();
        }
    }

    /** Signals {@code ready} without {@code outer}, as a test ends a wait it watched. */
    public void signalReady() {
        signal.lock();
        try {
            ready.signalAll();
        } finally {
            signal.unlock();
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
            notifyMonitor();
        } finally {
            outer.unlock();
        }
    }

    /** Notifies the monitor without {@code outer}, as a test ends a wait it watched. */
    public void notifyMonitor() {
        synchronized (monitor) {
            monitor.notifyAll();
        }
    }

    /**
     * Runs the buggy pair on two threads this bean starts, as sshj's reader threads are: neither is
     * a worker of the run, and both work for it through the woven {@code Thread.start}. Ends the
     * wait once the signaller is queued on {@code outer}.
     *
     * @throws InterruptedException if interrupted while joining
     */
    public void onThreadsOfItsOwn() throws InterruptedException {
        Thread waiter = new Thread(() -> {
            try {
                awaitHoldingOuter(DEADLINE_NANOS / 1_000_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "own-waiter");
        waiter.start();
        until(() -> waiter.getState() == Thread.State.TIMED_WAITING);
        Thread signaller = new Thread(this::signalThroughOuter, "own-signaller");
        signaller.start();
        until(() -> outerHasQueued(signaller));
        signalReady();
        waiter.join();
        signaller.join();
    }

    private static void until(java.util.function.BooleanSupplier condition) {
        long deadline = System.nanoTime() + DEADLINE_NANOS;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("never got there");
            }
            Thread.onSpinWait();
        }
    }
}
