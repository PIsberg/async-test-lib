package com.example.agentfixture;

import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;

/**
 * Loops that only look at a field, {@code waits...}, reads that only ask whether a field names the current thread,
 * {@code asks...}, and neither, {@code not...} (#2292).
 */
public class WaitingShapes {

    private volatile int turn;
    private volatile boolean ready;
    private static volatile boolean open;
    private volatile Thread owner;
    private int plain;
    private final int[] cells = new int[1];

    void waitsWithNoBody(int mine) {
        while (turn != mine) {
        }
    }

    void waitsSpinning(int mine) {
        while (turn != mine) {
            Thread.onSpinWait();
        }
    }

    void waitsOnAStatic() {
        while (!open) {
            Thread.yield();
        }
    }

    void waitsWithTheTestLast() {
        do {
            LockSupport.parkNanos(this, 1_000L);
        } while (!ready);
    }

    int waitsWithALocal(int mine) {
        int seen;
        while ((seen = turn) != mine) {
            Thread.onSpinWait();
        }
        return seen;
    }

    void waitsAsleep() {
        while (!ready) {
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    void waitsForAWhile(long nanos) throws TimeoutException {
        long deadline = System.nanoTime() + nanos;
        int spins = 0;
        while (!ready) {
            if (++spins > 100 && System.nanoTime() > deadline) {
                throw new TimeoutException("not ready");
            }
        }
    }

    void waitsForOneOfTwo() {
        for (;;) {
            int now = turn;
            if (now == 1 || now == 2) {
                break;
            }
        }
    }

    void waitsInsideALoopThatActs(int rounds) {
        for (int i = 0; i < rounds; i++) {
            while (turn != i) {
                Thread.onSpinWait();
            }
            turn = i + 1;
        }
    }

    void notInALoop(int mine) {
        if (turn != mine) {
            turn = mine;
        }
    }

    void notWhereItStores(int limit) {
        while (turn < limit) {
            turn = turn + 1;
        }
    }

    void notWhereItStoresElsewhere(int limit) {
        while (turn < limit) {
            plain = plain + 1;
        }
    }

    void notWhereItStoresInAnArray(int limit) {
        while (turn < limit) {
            cells[0] = 1;
        }
    }

    void notWhereItCallsTheProgram(int limit) {
        while (turn < limit) {
            step();
        }
    }

    void notWhereItCallsBack(Runnable idle) {
        while (!ready) {
            idle.run();
        }
    }

    void notWhereItTakesAMonitor() {
        while (!ready) {
            synchronized (this) {
                Thread.onSpinWait();
            }
        }
    }

    void notThroughAGetter() {
        while (!isReady()) {
            Thread.onSpinWait();
        }
    }

    void notWhereItWakesAnother() {
        while (!ready) {
            LockSupport.unpark(owner);
        }
    }

    private Thread holder;
    private static Thread keeper;
    private WaitingShapes other;

    boolean asksWithTheCall() {
        return holder == Thread.currentThread();
    }

    boolean asksTheOtherWayRound() {
        return Thread.currentThread() != holder;
    }

    int asksWithALocal() {
        Thread me = Thread.currentThread();
        if (holder == me) {
            return 1;
        }
        return me == holder ? 2 : 3;
    }

    static boolean asksAStaticInAStaticMethod() {
        Thread me = Thread.currentThread();
        return me == keeper;
    }

    boolean asksThroughAnotherObject() {
        return Thread.currentThread() == other.other.holder;
    }

    boolean asksAVolatile() {
        return owner == Thread.currentThread();
    }

    boolean notOfAParameter(Thread asked) {
        return holder == asked;
    }

    boolean notOfAParameterGivenTheCaller(Thread asked) {
        if (asked == null) {
            asked = Thread.currentThread();
        }
        return holder == asked;
    }

    boolean notOfALocalThatMayBeAnother(boolean mine) {
        Thread asked = Thread.currentThread();
        if (!mine) {
            asked = keeper;
        }
        return holder == asked;
    }

    boolean notOfOneOfTwo(boolean mine, Thread asked) {
        return (mine ? asked : Thread.currentThread()) == holder;
    }

    boolean notWhereTheThreadIsKept() {
        Thread found = holder;
        return found == Thread.currentThread() || found == null;
    }

    boolean notWhetherThereIsOne() {
        return holder != null;
    }

    boolean notOfTwoFields() {
        return holder == owner;
    }

    private boolean isReady() {
        return ready;
    }

    private void step() {
        turn = turn + 1;
    }
}
