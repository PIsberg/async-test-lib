package com.example.agentfixture;

/**
 * Objects handed from one thread to another through a field or an array that is read and written
 * under one {@code java.util.concurrent} lock, for #1723. The helpers take no lock themselves and
 * run under their caller's, as Druid's {@code pollLast} and commons-pool2's {@code unlinkFirst} do.
 * The locks are fields of the superclass, so only a look there tells that this class has one.
 */
public class LockGuardedPoolBean extends LockGuardedPoolBase {

    /** A pooled object. */
    public static class Item {
        public int uses;
    }

    private Item free = new Item();

    private final Item[] slots = {new Item(), null};

    private int count = 1;

    /** Takes the item from the field under the lock, uses it, and puts it back under the lock. */
    public int useThroughTheField() {
        Item item;
        lock.lock();
        try {
            item = free;
        } finally {
            lock.unlock();
        }
        int uses = ++item.uses;
        lock.lock();
        try {
            free = item;
        } finally {
            lock.unlock();
        }
        return uses;
    }

    /** The same through the array, whose slots are read and written in the method that locks. */
    public int useThroughTheArray() {
        Item item;
        lock.lock();
        try {
            item = slots[0];
        } finally {
            lock.unlock();
        }
        int uses = ++item.uses;
        lock.lock();
        try {
            slots[0] = item;
        } finally {
            lock.unlock();
        }
        return uses;
    }

    /** The same through the array, in helpers called under the lock. */
    public int useThroughHelpers() {
        Item item;
        lock.lock();
        try {
            item = poll();
        } finally {
            lock.unlock();
        }
        int uses = ++item.uses;
        lock.lock();
        try {
            put(item);
        } finally {
            lock.unlock();
        }
        return uses;
    }

    private Item poll() {
        count--;
        Item item = slots[count];
        slots[count] = null;
        return item;
    }

    private void put(Item item) {
        slots[count] = item;
        count++;
    }

    /** Broken: takes the item under a lock the last owner never held. */
    public int useTakenUnderAnotherLock() {
        Item item;
        otherLock.lock();
        try {
            item = slots[0];
        } finally {
            otherLock.unlock();
        }
        return ++item.uses;
    }

    /** Broken: takes the item under no lock. */
    public int useTakenWithoutTheLock() {
        return ++slots[0].uses;
    }

    /** Broken: goes on using the item after giving it back. */
    public int useAfterGivingItBack() {
        useThroughHelpers();
        return ++slots[0].uses;
    }
}
