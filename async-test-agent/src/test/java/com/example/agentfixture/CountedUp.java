package com.example.agentfixture;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;

/** Parties that count themselves in and compare the count with how many there are (#2266). */
public class CountedUp {

    private static final AtomicIntegerFieldUpdater<CountedUp> FIELD =
            AtomicIntegerFieldUpdater.newUpdater(CountedUp.class, "field");

    private static final AtomicLongFieldUpdater<CountedUp> LONG_FIELD =
            AtomicLongFieldUpdater.newUpdater(CountedUp.class, "longField");

    private final AtomicLong bytes = new AtomicLong();
    private final AtomicLong allBytes = new AtomicLong();
    volatile long longField;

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

    public boolean longEqualToTheNumber() {
        return bytes.incrementAndGet() == parties.length;
    }

    public boolean theLongNumberFirst() {
        long all = parties.length;
        return all == bytes.addAndGet(1L);
    }

    public boolean longNotYet() {
        if (bytes.incrementAndGet() != parties()) {
            return false;
        }
        return true;
    }

    public boolean longAtLeast() {
        return bytes.incrementAndGet() >= parties.length;
    }

    public boolean longAtMostFirst() {
        return parties.length <= bytes.incrementAndGet();
    }

    public boolean longKeptInALocal() {
        long all = parties.length;
        long count = bytes.incrementAndGet();
        return count == all;
    }

    public boolean longAssignedInTheTest() {
        long count;
        return (count = bytes.incrementAndGet()) == parties.length && count > 0;
    }

    public boolean theLongBefore() {
        return bytes.getAndIncrement() == parties.length - 1L;
    }

    public boolean throughALongUpdater() {
        return LONG_FIELD.incrementAndGet(this) == parties.length;
    }

    /** {@return whether the count of an {@code int} counter met a {@code long}} */
    public boolean anIntAgainstALong() {
        long all = parties.length;
        return done.incrementAndGet() == all;
    }

    public boolean longOverTheLimit() {
        return bytes.incrementAndGet() > parties.length;
    }

    /** {@return whether the count is one, asked after a limit check that the count just met} */
    public boolean aLimitAndThenAnotherLook() {
        long count = bytes.incrementAndGet();
        if (count > parties.length) {
            return false;
        }
        return count == 1L;
    }

    public boolean theLongLimitUnder() {
        return parties.length < bytes.incrementAndGet();
    }

    public boolean noLongSlotLeft() {
        return bytes.getAndIncrement() >= parties.length;
    }

    /** A gauge, kept while another {@code long} counter that only goes up passes the same number. */
    public boolean whileAnotherLongGoesUp() {
        long now = bytes.incrementAndGet();
        allBytes.incrementAndGet();
        return now == parties.length;
    }

    /** {@return how the count compares with the number, by a branch for each answer} */
    public int comparedBothWays() {
        long count = bytes.incrementAndGet();
        if (count < parties.length) {
            return -1;
        }
        return count > parties.length ? 1 : 0;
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

    /** The same, where the other counter goes up in a callback the JDK runs. */
    public boolean whileACallbackCounts() {
        int now = done.incrementAndGet();
        List.of(total).forEach(other -> other.incrementAndGet()); // a method reference would not be woven
        return now == parties.length;
    }

    /** The same, where the number itself is counted. */
    public boolean whileTheNumberIsCounted() {
        return done.incrementAndGet() == countedParties();
    }

    private int countedParties() {
        total.incrementAndGet();
        return parties.length;
    }

    /** The same, where the other counter goes up further down in a loop. */
    public boolean whileALoopCounts() {
        boolean last = false;
        int now = done.incrementAndGet();
        for (int i = 0; i < 2; i++) {
            last = i == 1 && now == parties.length;
            if (i == 0) {
                total.incrementAndGet();
            }
        }
        return last;
    }

    /** The same, where one increment counts both, and the first count is kept. */
    public boolean whileALoopCountsBoth() {
        int now = 0;
        AtomicInteger[] both = {done, total};
        for (int i = 0; i < both.length; i++) {
            int count = both[i].incrementAndGet();
            if (i == 0) {
                now = count;
            }
        }
        return now == parties.length;
    }

    /** Counts something, then only looks at a gauge, by adding nothing. */
    public boolean lookedAt() {
        total.incrementAndGet();
        return done.addAndGet(0) == parties.length;
    }

    /** Counts itself in, does something that counts nothing, and only then looks. */
    public boolean afterACallOfItsOwn() {
        int now = done.incrementAndGet();
        parties();
        return now == parties.length;
    }

    /** Counts itself in and looks, unless something went wrong. */
    public boolean unlessItFailed() {
        int now = done.incrementAndGet();
        if (parties.length > 99) {
            mark();
            return false;
        }
        return now == parties.length;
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

    public void longLeave() {
        bytes.decrementAndGet();
    }

    public void startAgain() {
        done.set(0);
    }
}
