package com.example.agentfixture;

/**
 * A wait made inside a {@code synchronized} block the signaller must enter first (#2099): the
 * monitor form of {@link WaitHoldingLockBean}. The waiter holds {@code outer} while it waits on
 * {@code signal}, and the signaller blocks entering {@code outer} before it can notify. Each wait
 * is timed, so the cycle ends in a timeout rather than a hang.
 *
 * <p>Tests end a wait themselves ({@link #notifySignal()}) once the signaller is blocked, so nothing
 * depends on timing.
 */
public class WaitHoldingMonitorBean {

    private final Object outer = new Object();
    private final Object signal = new Object();
    private boolean signalled;

    /**
     * Waits on {@code signal} while holding {@code outer}.
     *
     * @param millis how long to wait
     * @throws InterruptedException if interrupted while waiting
     */
    public void waitHoldingOuter(long millis) throws InterruptedException {
        synchronized (outer) {
            synchronized (signal) {
                if (!signalled) {
                    signal.wait(millis);
                }
            }
        }
    }

    /**
     * The twin: leaves {@code outer} before it waits.
     *
     * @param millis how long to wait
     * @return whether it was notified before the time ran out
     * @throws InterruptedException if interrupted while waiting
     */
    public boolean waitAfterLeavingOuter(long millis) throws InterruptedException {
        synchronized (outer) {
            signalled = false;
        }
        synchronized (signal) {
            long deadline = System.nanoTime() + millis * 1_000_000L;
            while (!signalled) {
                long left = (deadline - System.nanoTime()) / 1_000_000L;
                if (left <= 0) {
                    return false;
                }
                signal.wait(left);
            }
            return true;
        }
    }

    /** Notifies {@code signal}, entering {@code outer} first. */
    public void notifyThroughOuter() {
        synchronized (outer) {
            notifySignal();
        }
    }

    /** Notifies {@code signal} without {@code outer}, as a test ends a wait it watched. */
    public void notifySignal() {
        synchronized (signal) {
            signalled = true;
            signal.notifyAll();
        }
    }
}
