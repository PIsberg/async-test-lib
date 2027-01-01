package com.example.agentfixture;

/**
 * {@code synchronized} methods of every shape a rewrite into blocks has to get right (#2113): values of two slots on the
 * stack at a return, branches and loops with frames, handlers and a {@code finally} of their own, a body that only throws,
 * one that calls itself, and a static one.
 */
public class SynchronizedMethodShapes {

    private int calls;

    /** {@return the sum, or -1 when the monitor is not held} */
    public synchronized long add(long a, double b) {
        calls++;
        return Thread.holdsLock(this) ? a + (long) b : -1L;
    }

    /** {@return the calls so far; several returns, and frames between them} */
    public synchronized int branches(int n) {
        calls++;
        for (int i = 0; i < n; i++) {
            if (i == 3) {
                return Thread.holdsLock(this) ? i : -1;
            }
        }
        if (n < 0) {
            return -2;
        }
        return Thread.holdsLock(this) ? n : -1;
    }

    /** {@return what the handler and the finally made of it} */
    public synchronized String handles(Object o) {
        StringBuilder said = new StringBuilder();
        try {
            said.append(o.toString());
        } catch (NullPointerException e) {
            said.append("caught").append(Thread.holdsLock(this));
        } finally {
            said.append(";finally").append(Thread.holdsLock(this));
        }
        return said.toString();
    }

    /** Only throws. */
    public synchronized void fails() {
        throw new IllegalStateException("held " + Thread.holdsLock(this));
    }

    /** {@return n + (n - 1) + ... + 1, entering its own monitor n + 1 times} */
    public synchronized int recursive(int n) {
        return n == 0 ? 0 : n + recursive(n - 1);
    }

    /** {@return whether the block on the same monitor and the method both hold it} */
    public synchronized boolean nested() {
        synchronized (this) {
            calls++;
        }
        return Thread.holdsLock(this);
    }

    /** {@return whether the monitor of the class is held} */
    public static synchronized boolean onClass() {
        return Thread.holdsLock(SynchronizedMethodShapes.class);
    }

    /** Fails in a static method. */
    public static synchronized void classFails() {
        throw new IllegalStateException("held " + Thread.holdsLock(SynchronizedMethodShapes.class));
    }

    /** {@return the calls, without a monitor of its own} */
    public int calls() {
        return calls;
    }
}
