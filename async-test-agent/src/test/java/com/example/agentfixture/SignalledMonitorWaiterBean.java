package com.example.agentfixture;

/**
 * {@link SignalledWaiterBean} with a monitor: one role waits on it, one notifies, and one spins until that
 * happened. The notifier needs the monitor the waiter lets go of while it waits.
 */
public final class SignalledMonitorWaiterBean {

    private final Object monitor = new Object();
    private boolean ready;
    private volatile boolean signalled;
    private final int[] spins = new int[1];

    /**
     * Waits, holding the monitor twice, until {@link #signal} has run.
     *
     * @param overload which {@code Object.wait} to call: 0 for no arguments, 1 or 2 for the timed ones
     */
    public void await(int overload) throws InterruptedException {
        synchronized (monitor) {
            synchronized (monitor) {
                while (!ready) {
                    switch (overload) {
                        case 0 -> monitor.wait();
                        case 1 -> monitor.wait(60_000L);
                        default -> monitor.wait(60_000L, 1);
                    }
                }
            }
        }
    }

    /** Lets the waiter go, and then the spinner. */
    public void signal() {
        synchronized (monitor) {
            ready = true;
            monitor.notifyAll();
        }
        signalled = true;
    }

    /** Spins until {@link #signal} has run, over an array element so that {@code arrays=true} sees it run. */
    public void spin() {
        while (!signalled) {
            spins[0]++;
        }
    }
}
