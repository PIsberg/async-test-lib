package com.example.agentfixture;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;

/** Parties that count themselves in and compare the count with how many there are (#2266). */
public class CountedUp {

    private static final AtomicIntegerFieldUpdater<CountedUp> FIELD =
            AtomicIntegerFieldUpdater.newUpdater(CountedUp.class, "field");

    private final AtomicInteger done = new AtomicInteger();
    private final AtomicInteger total = new AtomicInteger();
    private final int[] parties;
    volatile int field;

    /** {@return a counter for {@code parties} parties} */
    public CountedUp(int parties) {
        this.parties = new int[parties];
    }

    private int parties() {
        return parties.length;
    }

    public boolean equalToTheNumber() {
        return done.incrementAndGet() == parties.length;
    }

    public boolean theNumberFirst() {
        return parties.length == done.incrementAndGet();
    }

    public boolean notYet() {
        if (done.incrementAndGet() != parties()) {
            return false;
        }
        return true;
    }

    public boolean atLeast() {
        return done.incrementAndGet() >= parties.length;
    }

    public boolean atMostFirst() {
        return parties.length <= done.incrementAndGet();
    }

    public boolean keptInALocal() {
        int all = parties.length;
        int count = done.incrementAndGet();
        return count == all;
    }

    public boolean assignedInTheTest() {
        int count;
        return (count = done.incrementAndGet()) == parties.length && count > 0;
    }

    public boolean theOneBefore() {
        return done.getAndIncrement() == parties.length - 1;
    }

    public boolean added() {
        return done.addAndGet(1) == Math.max(parties.length, 1);
    }

    public boolean throughAnUpdater() {
        return FIELD.incrementAndGet(this) == parties.length;
    }

    /** {@return whether the caller is one too many: the last one let in has waited for nobody} */
    public boolean overTheLimit() {
        return done.incrementAndGet() > parties.length;
    }

    public boolean theLimitUnder() {
        return parties.length < done.incrementAndGet();
    }

    /** {@return whether the caller is one too many, by what the count was before it} */
    public boolean noSlotLeft() {
        return done.getAndIncrement() >= parties.length;
    }

    public boolean slotTaken() {
        int slot;
        return !((slot = done.getAndIncrement()) < parties.length) && slot > 0;
    }

    public boolean amongTheParties() {
        int[] numbers = {parties.length};
        return done.incrementAndGet() == numbers[0];
    }

    /** A gauge, kept while another counter that only goes up passes the same number. */
    public boolean whileAnotherGoesUp() {
        int now = done.incrementAndGet();
        total.incrementAndGet();
        return now == parties.length;
    }

    /** The same, where the other counter goes up in a method called. */
    public boolean whileAnotherIsMarked() {
        int now = done.incrementAndGet();
        mark();
        return now == parties.length;
    }

    private void mark() {
        total.incrementAndGet();
    }

    /** Counts something, then compares a gauge it has lowered. */
    public boolean loweredToTheNumber() {
        total.incrementAndGet();
        return done.addAndGet(-1) == parties.length;
    }

    /** Counts, and compares something else that happens to be the same number. */
    public boolean notCompared(int other) {
        done.incrementAndGet();
        return other == parties.length;
    }

    /** Counts, keeps the count, and compares something else that happens to be the same number. */
    public boolean anotherCompared(int other) {
        int count = done.incrementAndGet();
        return other == parties.length && count > 0;
    }

    public void leave() {
        done.decrementAndGet();
    }

    public void startAgain() {
        done.set(0);
    }
}
