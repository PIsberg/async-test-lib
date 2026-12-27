package com.example.agentfixture;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.atomic.AtomicBoolean;

/** Plain fields that one thread at a time has, by what it found in a number or a flag, and twins that it does not (#2292). */
public class SwapOwnerBean {

    private static final VarHandle WIP;
    private static final VarHandle SIDED;
    private static final VarHandle LONG_WIP;
    private static final VarHandle LATE;

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            WIP = lookup.findVarHandle(SwapOwnerBean.class, "wip", int.class);
            SIDED = lookup.findVarHandle(SwapOwnerBean.class, "sided", int.class);
            LONG_WIP = lookup.findVarHandle(SwapOwnerBean.class, "longWip", long.class);
            LATE = lookup.findVarHandle(SwapOwnerBean.class, "late", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private volatile int wip;
    private volatile int sided;
    private volatile long longWip;
    private volatile int late;

    private int drainedCount;
    private int sidedCount;
    private long longCount;
    private int lateCount;

    /** The drain loop of Reactor and RxJava, on a counter behind a handle. */
    public void drain() {
        if ((int) WIP.getAndAdd(this, 1) != 0) {
            return;
        }
        int missed = 1;
        do {
            drainedCount = drainedCount + 1;
            missed = (int) WIP.getAndAdd(this, -missed) - missed;
        } while (missed != 0);
    }

    /** The same, in by an acquiring update and out by a releasing one. */
    public void drainWithOneSideEach() {
        if ((int) SIDED.getAndAddAcquire(this, 1) != 0) {
            return;
        }
        int missed = 1;
        do {
            sidedCount = sidedCount + 1;
            missed = (int) SIDED.getAndAddRelease(this, -missed) - missed;
        } while (missed != 0);
    }

    /** The same on a {@code long}, left by a swap of what was counted for 0. */
    public void drainALong() {
        if ((long) LONG_WIP.getAndAdd(this, 1L) != 0L) {
            return;
        }
        long seen = 1L;
        do {
            longCount = longCount + 1L;
            seen = longWip;
        } while (!LONG_WIP.compareAndSet(this, seen, 0L));
    }

    /** Racy: the count that comes after the loop is no longer the owner's. */
    public void drainAndCountTooLate() {
        if ((int) LATE.getAndAdd(this, 1) != 0) {
            return;
        }
        int missed = 1;
        do {
            missed = (int) LATE.getAndAdd(this, -missed) - missed;
        } while (missed != 0);
        lateCount = lateCount + 1;
    }

    /** Two threads bring a half each, and one of them puts the halves together. */
    public static class Meeting {

        private final AtomicBoolean isSecond = new AtomicBoolean();
        private final AtomicBoolean isHasty = new AtomicBoolean();
        private int leftHalf;
        private int rightHalf;
        private int hastyLeft;
        private int hastyRight;

        /** {@return both halves for the second, who finds the first's there; 0 for the first} */
        public int bring(boolean left) {
            if (left) {
                leftHalf = 1;
            } else {
                rightHalf = 2;
            }
            return isSecond.compareAndSet(false, true) ? 0 : leftHalf + rightHalf;
        }

        /** Racy: the first does not wait for the second. */
        public int bringAndLeave(boolean left) {
            if (left) {
                hastyLeft = 1;
            } else {
                hastyRight = 2;
            }
            return isHasty.compareAndSet(false, true) ? hastyLeft + hastyRight : 0;
        }
    }
}
