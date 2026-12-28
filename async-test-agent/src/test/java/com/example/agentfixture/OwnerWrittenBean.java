package com.example.agentfixture;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Volatile fields that only whoever has the lock writes, as hand-written locks and barriers keep them, and racy twins (#2292). */
public class OwnerWrittenBean {

    private static final int PARTIES = 4;

    private final AtomicInteger next = new AtomicInteger();
    private volatile int serving;
    private int ticketCount;

    /** A ticket lock: whoever holds the ticket that is served is the only one to write {@code serving}. */
    public void ticketLock() {
        int ticket = next.getAndIncrement();
        while (serving != ticket) {
            Thread.onSpinWait();
        }
        ticketCount = ticketCount + 1;
        serving = serving + 1;
    }

    /** {@return one, after a while} It keeps a racy window open, or few cores can go a whole run without two threads in it. */
    private static int oneLater() {
        try {
            Thread.sleep(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 1;
    }

    private volatile int hastyServing;

    /** Racy: whoever comes calls the next number, with no turn of its own. */
    public void noTicket() {
        hastyServing = hastyServing + oneLater();
    }

    private volatile int turn;
    private int turnCount;

    /** Two threads take turns: each waits for its number and then hands over the other's. */
    public void takeTurns(int mine) {
        for (int i = 0; i < 3; i++) {
            while (turn != mine) {
                Thread.onSpinWait();
            }
            turnCount = turnCount + 1;
            turn = 1 - mine;
        }
    }

    private volatile boolean full;
    private int slot;

    /** One puts a value in and raises the flag, the other takes it out and lowers it. */
    public void handOver(boolean puts) {
        for (int i = 0; i < 3; i++) {
            while (full == puts) {
                Thread.onSpinWait();
            }
            slot = puts ? i + 1 : 0;
            full = puts;
        }
    }

    private volatile boolean offered;
    private final AtomicBoolean accepted = new AtomicBoolean();
    private int parcel;

    /** One offers and waits for the other's word that it has it; the other lowers the flag before it says so. */
    public void shakeHands(boolean offers) {
        for (int i = 0; i < 3; i++) {
            if (offers) {
                parcel = i;
                offered = true;
                while (!accepted.get()) {
                    Thread.onSpinWait();
                }
                accepted.set(false);
            } else {
                while (!offered) {
                    Thread.onSpinWait();
                }
                offered = false;
                parcel = -1;
                accepted.set(true);
            }
        }
    }

    private volatile boolean busy;
    private int brokenCount;

    /** Racy: two threads that find the flag down both raise it. */
    public void brokenLock() {
        while (busy) {
            Thread.onSpinWait();
        }
        oneLater();
        busy = true;
        brokenCount = brokenCount + 1;
        busy = false;
    }

    private final AtomicInteger arrived = new AtomicInteger();
    private volatile int phase;
    private int phaseCount;

    /** A barrier: the last to arrive is the only one to write {@code phase}, and the others wait for it. */
    public void barrier() {
        int mine = phase;
        if (arrived.incrementAndGet() == PARTIES) {
            phaseCount = phaseCount + 1;
            arrived.set(0);
            phase = phase + 1;
            return;
        }
        while (phase == mine) {
            Thread.onSpinWait();
        }
    }

    private volatile int hastyPhase;

    /** Racy: each one who arrives moves the phase on. */
    public void barrierOfOne() {
        if (hastyPhase >= 0) {
            hastyPhase = hastyPhase + oneLater();
        }
    }

    private volatile Thread owner;
    private final AtomicInteger held = new AtomicInteger();
    private int depth;
    private int reentrantCount;

    /** A reentrant lock: only its owner writes {@code owner}, and only it finds itself there. */
    public void reentrantLock() {
        lock();
        try {
            lock();
            try {
                reentrantCount = reentrantCount + 1;
            } finally {
                unlock();
            }
        } finally {
            unlock();
        }
    }

    private void lock() {
        if (owner == Thread.currentThread()) {
            depth = depth + 1;
            return;
        }
        while (!held.compareAndSet(0, 1)) {
            Thread.onSpinWait();
        }
        owner = Thread.currentThread();
        depth = 1;
    }

    private void unlock() {
        depth = depth - 1;
        if (depth == 0) {
            owner = null;
            held.set(0);
        }
    }

    /** One who waits in the queue of {@link #queueLock}. */
    private static final class Node {
        private volatile boolean locked = true;
        private volatile Node next;
    }

    private final AtomicReference<Node> tail = new AtomicReference<>();
    private int queueCount;

    /** An MCS lock: each waits for a flag in its own node, which whoever had the lock before clears. */
    public void queueLock() {
        Node node = new Node();
        Node before = tail.getAndSet(node);
        if (before != null) {
            before.next = node;
            while (node.locked) {
                Thread.onSpinWait();
            }
        }
        queueCount = queueCount + 1;
        if (node.next == null) {
            if (tail.compareAndSet(node, null)) {
                return;
            }
            while (node.next == null) {
                Thread.onSpinWait();
            }
        }
        node.next.locked = false;
    }
}
