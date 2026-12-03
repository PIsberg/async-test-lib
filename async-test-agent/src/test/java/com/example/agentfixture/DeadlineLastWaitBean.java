package com.example.agentfixture;

/**
 * A wait loop left by its predicate test while the deadline test, last in the body, closes it
 * (#1725). Apache MINA SSHD's {@code DefaultSshFuture.await0} is this shape.
 */
public class DeadlineLastWaitBean {

    private boolean done;

    /** Sets the flag and notifies, a moment after the caller has started to wait. */
    public static DeadlineLastWaitBean signalledSoon() {
        DeadlineLastWaitBean bean = new DeadlineLastWaitBean();
        Thread signaller = new Thread(() -> {
            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            bean.signal();
        });
        signaller.start();
        return bean;
    }

    private synchronized void signal() {
        done = true;
        notifyAll();
    }

    /** Correct: the flag is read before the first wait and after each one. */
    public synchronized void awaitGuarded() throws InterruptedException {
        long end = System.currentTimeMillis() + 5_000;
        if (done) {
            return;
        }
        for (;;) {
            wait(1000);
            if (done) {
                return;
            }
            if (System.currentTimeMillis() >= end) {
                return;
            }
        }
    }

    /** The defect: one wait behind an if, inside a loop that only counts. */
    public synchronized void awaitOnceInACountingLoop() throws InterruptedException {
        int rounds = 0;
        do {
            if (!done) {
                wait(1000);
            }
            rounds++;
        } while (rounds < 2);
    }
}
