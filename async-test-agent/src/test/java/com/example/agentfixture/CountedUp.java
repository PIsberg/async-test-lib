package com.example.agentfixture;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;

/** Parties that count themselves in and compare the count with how many there are (#2266). */
public class CountedUp {

    private static final AtomicIntegerFieldUpdater<CountedUp> FIELD =
            AtomicIntegerFieldUpdater.newUpdater(CountedUp.class, "field");

    private final AtomicInteger done = new AtomicInteger();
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
