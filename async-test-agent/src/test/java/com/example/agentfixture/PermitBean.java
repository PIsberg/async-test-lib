package com.example.agentfixture;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;

/** Permits kept in an atomic counter, taken by a decrement that is taken back when there was none, and racy twins (#2292). */
public class PermitBean {

    private final AtomicInteger spinPermits = new AtomicInteger(1);
    private int spinCount;

    /** Tries until it has the one permit. */
    public void spin() {
        while (spinPermits.decrementAndGet() < 0) {
            spinPermits.incrementAndGet();
            Thread.onSpinWait();
        }
        spinCount = spinCount + 1;
        spinPermits.incrementAndGet();
    }

    private final AtomicInteger tryPermits = new AtomicInteger(1);
    private int tryCount;

    /** Tries once, with the number in a local. */
    public void tryOnce() {
        int left = tryPermits.decrementAndGet();
        if (left >= 0) {
            tryCount = tryCount + 1;
        }
        tryPermits.incrementAndGet();
    }

    private final AtomicInteger beforePermits = new AtomicInteger(1);
    private int beforeCount;

    /** Asks what there was before it took one. */
    public void askBefore() {
        if (beforePermits.getAndDecrement() > 0) {
            beforeCount = beforeCount + 1;
        }
        beforePermits.incrementAndGet();
    }

    private final AtomicLong longPermits = new AtomicLong(1);
    private int longCount;

    /** The same with a {@code long}. */
    public void tryLong() {
        if (longPermits.decrementAndGet() >= 0) {
            longCount = longCount + 1;
        }
        longPermits.incrementAndGet();
    }

    private static final AtomicIntegerFieldUpdater<PermitBean> FIELD =
            AtomicIntegerFieldUpdater.newUpdater(PermitBean.class, "fieldPermits");
    private volatile int fieldPermits = 1;
    private int fieldCount;

    /** The same through a field updater. */
    public void tryField() {
        if (FIELD.decrementAndGet(this) >= 0) {
            fieldCount = fieldCount + 1;
        }
        FIELD.incrementAndGet(this);
    }

    /** {@return one, after a while} It keeps a racy window open. */
    private static int oneLater() {
        try {
            Thread.sleep(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 1;
    }

    private final AtomicInteger twoPermits = new AtomicInteger(2);
    private int sharedByTwo;

    /** Racy: two have a permit at the same time. */
    public void twoAtATime() {
        if (twoPermits.decrementAndGet() >= 0) {
            sharedByTwo = sharedByTwo + oneLater();
        }
        twoPermits.incrementAndGet();
    }

    private final AtomicInteger budget = new AtomicInteger(1_000_000);
    private int spent;

    /** Racy: a budget lets everybody in until it is used up, and is never given back. */
    public void withinABudget() {
        if (budget.decrementAndGet() >= 0) {
            spent = spent + oneLater();
        }
    }
}
