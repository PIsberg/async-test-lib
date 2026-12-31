package com.example.agentfixture;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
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

    private final AtomicInteger state = new AtomicInteger();
    private Thread holder;
    private int holderCount;

    /**
     * A reentrant lock with a plain owner, as {@code AbstractQueuedSynchronizer} keeps it: whoever finds the lock taken asks
     * whether it is its own, and no answer another thread's store could give is its own.
     */
    public void plainOwnerLock() {
        takeState();
        try {
            takeState();
            try {
                holderCount = holderCount + oneLater();
            } finally {
                giveBackState();
            }
        } finally {
            giveBackState();
        }
    }

    private void takeState() {
        Thread me = Thread.currentThread();
        while (true) {
            int found = state.get();
            if (found == 0) {
                if (state.compareAndSet(0, 1)) {
                    holder = me;
                    return;
                }
            } else if (holder == me) {
                state.set(found + 1);
                return;
            }
            Thread.onSpinWait();
        }
    }

    private void giveBackState() {
        if (Thread.currentThread() != holder) {
            throw new IllegalMonitorStateException();
        }
        int left = state.get() - 1;
        if (left == 0) {
            holder = null;
        }
        state.set(left);
    }

    private static final VarHandle ENTERED;

    static {
        try {
            ENTERED = MethodHandles.lookup().findVarHandle(OwnerWrittenBean.class, "entered", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private volatile int entered;
    private Thread enteredBy;

    /** The lock of {@link #plainOwnerLock}, on a field that a handle reaches. */
    public void handledCountLock() {
        enterCounted();
        enterCounted();
        leaveCounted();
        leaveCounted();
    }

    private void enterCounted() {
        Thread me = Thread.currentThread();
        while (true) {
            int found = (int) ENTERED.getAcquire(this);
            if (found == 0) {
                if (ENTERED.compareAndSet(this, 0, 1)) {
                    enteredBy = me;
                    return;
                }
            } else if (enteredBy == me) {
                ENTERED.setRelease(this, found + 1);
                return;
            }
            Thread.onSpinWait();
        }
    }

    private void leaveCounted() {
        int left = (int) ENTERED.getAcquire(this) - 1;
        if (left == 0) {
            enteredBy = null;
        }
        ENTERED.setRelease(this, left);
    }

    private final AtomicInteger visitors = new AtomicInteger();

    /** Racy: the first swaps the count from 0 to 1 as one takes a lock, and the others count on without a look at who did. */
    public void countVisitor() {
        if (!visitors.compareAndSet(0, 1)) {
            int before = visitors.get();
            oneLater();
            visitors.set(before + 1);
        }
    }

    private static final AtomicIntegerFieldUpdater<OwnerWrittenBean> BUSY =
            AtomicIntegerFieldUpdater.newUpdater(OwnerWrittenBean.class, "busyWith");
    private volatile int busyWith;
    private int workedCount;

    /** Whoever counts itself in first does the work and clears the count; those that come meanwhile leave it to that one. */
    public void workOneAtATime() {
        if (BUSY.getAndIncrement(this) == 0) {
            workedCount = workedCount + 1;
            busyWith = 0;
        }
    }

    private final AtomicInteger inside = new AtomicInteger();
    private int insideCount;

    /** A lock that all but the first to be counted step back from. */
    public void stepBackLock() {
        while (inside.updateAndGet(n -> n + 1) != 1) {
            inside.updateAndGet(n -> n - 1);
            Thread.onSpinWait();
        }
        insideCount = insideCount + 1;
        inside.updateAndGet(n -> n - 1);
    }

    private final AtomicInteger hasty = new AtomicInteger();
    private int hastyCount;

    /** Racy: clears the count before the work is done. */
    public void workAfterLettingGo() {
        if (hasty.getAndIncrement() == 0) {
            int before = hastyCount;
            hasty.set(0);
            hastyCount = before + oneLater();
        }
    }

    private Thread claimant;

    /** Racy: whoever is not the claimant becomes it, and two may think they are. */
    public void claimUnlessMine() {
        if (claimant != Thread.currentThread()) {
            oneLater();
            claimant = Thread.currentThread();
        }
    }

    private Thread firstComer;

    /** Racy: two find that nobody was here. */
    public void claimWhenNobodys() {
        if (firstComer == null) {
            oneLater();
            firstComer = Thread.currentThread();
        }
        oneLater();
        firstComer = null;
    }

    private volatile Thread listener;
    private Thread appointed;
    private boolean heard;

    /** Racy: one names the other the owner with a plain store, and the other asks whether it is, which nothing orders. */
    public void appoint(boolean listens) {
        if (listens) {
            listener = Thread.currentThread();
            for (int i = 0; i < 20 && !heard; i++) {
                heard = appointed == Thread.currentThread();
                oneLater();
            }
            heard = false;
        } else {
            Thread other = listener;
            for (int i = 0; i < 5; i++) {
                oneLater();
                appointed = other;
            }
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
