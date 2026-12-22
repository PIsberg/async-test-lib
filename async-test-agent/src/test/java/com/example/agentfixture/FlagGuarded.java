package com.example.agentfixture;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/** Plain counters used by one thread at a time because of a flag, and some whose flag does not see to that (#2270). */
public final class FlagGuarded {

    /** What a pool lends. */
    public static final class Item {
        private boolean inUse;
        private int lentCount;
        private final StringBuilder lentText = new StringBuilder();
    }

    /** The usual hand-written pool. */
    public static final class Pool {
        private final List<Item> items = List.of(new Item(), new Item());

        synchronized Item borrow() throws InterruptedException {
            while (true) {
                for (Item item : items) {
                    if (!item.inUse) {
                        item.inUse = true;
                        return item;
                    }
                }
                wait();
            }
        }

        synchronized void giveBack(Item item) {
            item.inUse = false;
            notifyAll();
        }
    }

    /** A flag that is true when free, under a {@code ReentrantLock}. */
    public static final class Permit {
        private final Lock lock = new ReentrantLock();
        private final Condition freed = lock.newCondition();
        private boolean free = true;
        private int permitCount;

        void enter() throws InterruptedException {
            lock.lock();
            try {
                while (!free) {
                    freed.await();
                }
                free = false;
            } finally {
                lock.unlock();
            }
        }

        void leave() {
            lock.lock();
            try {
                free = true;
                freed.signal();
            } finally {
                lock.unlock();
            }
        }
    }

    /** Lets one caller in and turns the others away. */
    public static final class OneAtATime {
        private boolean running;
        private int runCount;

        boolean start() {
            synchronized (this) {
                if (running) {
                    return false;
                }
                running = true;
            }
            return true;
        }

        void end() {
            synchronized (this) {
                running = false;
            }
        }
    }

    /** Makes an item when none is free, which happens under load only. */
    public static final class GrowingPool {
        private final List<Grown> items = new ArrayList<>();

        synchronized Grown borrow() {
            for (Grown item : items) {
                if (!item.lent) {
                    item.lent = true;
                    return item;
                }
            }
            Grown added = new Grown();
            added.lent = true;
            items.add(added);
            return added;
        }

        synchronized void giveBack(Grown item) {
            item.lent = false;
        }
    }

    /** What {@link GrowingPool} lends. */
    public static final class Grown {
        private boolean lent;
        private int grownCount;
    }

    /** Looks at the flag, notes that it is set, and goes on all the same. */
    public static final class LooksAndGoesOn {
        private boolean entered;
        private int overlaps;
        private int goesOnCount;

        synchronized void enter() {
            if (entered) {
                overlaps++;
            }
            entered = true;
        }

        synchronized void leave() {
            entered = false;
        }
    }

    /** Says that somebody is at work, and keeps nobody out. */
    public static final class Indicator {
        private boolean active;
        private int indicatorCount;

        synchronized void set(boolean now) {
            active = now;
        }
    }

    /** Looks at the flag in one block and sets it in the next. */
    public static final class LooksTooEarly {
        private boolean taken;
        private int tooEarlyCount;

        boolean enter() {
            synchronized (this) {
                if (taken) {
                    return false;
                }
            }
            synchronized (this) {
                taken = true;
            }
            return true;
        }

        synchronized void leave() {
            taken = false;
        }
    }

    /** The same with a {@code Lock}. */
    public static final class LooksTooEarlyWithALock {
        private final Lock lock = new ReentrantLock();
        private boolean taken;

        boolean enter() {
            lock.lock();
            boolean busy = taken;
            lock.unlock();
            lock.lock();
            try {
                taken = !busy;
                return !busy;
            } finally {
                lock.unlock();
            }
        }
    }

    private final Pool pool = new Pool();
    private final Permit permit = new Permit();
    private final OneAtATime single = new OneAtATime();
    private final Indicator indicator = new Indicator();
    private final GrowingPool growing = new GrowingPool();
    private final LooksAndGoesOn goesOn = new LooksAndGoesOn();
    private final LooksTooEarly early = new LooksTooEarly();
    private final OneAtATime skipped = new OneAtATime();
    private int skippedCount;

    public void useAnItem() throws InterruptedException {
        Item item = pool.borrow();
        try {
            item.lentCount++;
            item.lentText.append('x');
        } finally {
            pool.giveBack(item);
        }
    }

    public void underAPermit() throws InterruptedException {
        permit.enter();
        try {
            permit.permitCount++;
        } finally {
            permit.leave();
        }
    }

    public void oneAtATime() {
        if (single.start()) {
            try {
                single.runCount++;
            } finally {
                single.end();
            }
        }
    }

    public void underAnIndicator() {
        indicator.set(true);
        indicator.indicatorCount++;
        indicator.set(false);
    }

    public void useAnItemOfAGrowingPool() {
        Grown item = growing.borrow();
        item.grownCount++;
        growing.giveBack(item);
    }

    public void lookingAndGoingOn() {
        goesOn.enter();
        goesOn.goesOnCount++;
        goesOn.leave();
    }

    public void lookingTooEarly() {
        if (early.enter()) {
            early.tooEarlyCount++;
            early.leave();
        }
    }

    /** Runs {@code inside} after each kind of entry. */
    public void enterEach(Runnable afterAGoodOne, Runnable afterABadOne) {
        OneAtATime good = new OneAtATime();
        good.start();
        afterAGoodOne.run();
        good.end();
        GrowingPool pool = new GrowingPool();
        Grown item = pool.borrow();
        afterAGoodOne.run();
        pool.giveBack(item);
        new LooksAndGoesOn().enter();
        afterABadOne.run();
        new LooksTooEarly().enter();
        afterABadOne.run();
        new LooksTooEarlyWithALock().enter();
        afterABadOne.run();
    }

    /** Some callers go in without asking. */
    public void skippingTheFlag(boolean skip) {
        if (skip) {
            skippedCount++;
        } else if (skipped.start()) {
            skippedCount++;
            skipped.end();
        }
    }
}
