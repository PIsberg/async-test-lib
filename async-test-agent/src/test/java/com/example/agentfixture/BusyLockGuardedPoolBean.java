package com.example.agentfixture;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A pool of {@value #SIZE} objects used only under one lock (#1753): more objects than the lock
 * remembers hand-offs for. Each use takes the next object, uses it, and puts it back, so after
 * {@value #SIZE} uses the next one takes an object that {@value #SIZE} put-backs ago was stored.
 */
public class BusyLockGuardedPoolBean {

    /** How many objects the pool holds. */
    public static final int SIZE = 16;

    /** A pooled object. */
    public static class Item {
        public int uses;
    }

    private final Lock lock = new ReentrantLock();
    private final Lock otherLock = new ReentrantLock();

    private final Item[] ring = new Item[SIZE];
    private int next;

    private final List<Item> queue = new ArrayList<>();

    /** The object used last, a second container the pool puts each object into (#1753). */
    private final List<Item> lastUsed = new ArrayList<>(List.of(new Item()));

    /** Fills both forms of the pool. */
    public BusyLockGuardedPoolBean() {
        for (int i = 0; i < SIZE; i++) {
            ring[i] = new Item();
            queue.add(new Item());
        }
    }

    /** {@return the uses} Takes the next slot of the array under the lock and puts it back there. */
    public int useFromTheArray() {
        Item item;
        int slot;
        lock.lock();
        try {
            slot = next;
            next = (next + 1) % SIZE;
            item = ring[slot];
        } finally {
            lock.unlock();
        }
        int uses = ++item.uses;
        lock.lock();
        try {
            ring[slot] = item;
        } finally {
            lock.unlock();
        }
        return uses;
    }

    /**
     * {@return the uses} Takes the head of the list under the lock and puts it back at the tail.
     * An {@code ArrayList}, not a deque: a deque's hand-off is tracked another way.
     */
    public int useFromTheList() {
        Item item;
        lock.lock();
        try {
            item = queue.remove(0);
        } finally {
            lock.unlock();
        }
        int uses = ++item.uses;
        lock.lock();
        try {
            queue.add(item);
        } finally {
            lock.unlock();
        }
        return uses;
    }

    /**
     * {@return the uses} The same as {@link #useFromTheList}, but each object is also put into a
     * second list under the lock, after the first, as HttpClient 4 puts an entry back into its
     * route's list and then the pool's.
     */
    public int useFromTheListAndRecordIt() {
        Item item;
        lock.lock();
        try {
            item = queue.remove(0);
        } finally {
            lock.unlock();
        }
        int uses = ++item.uses;
        lock.lock();
        try {
            queue.add(item);
            lastUsed.set(0, item);
        } finally {
            lock.unlock();
        }
        return uses;
    }

    /** {@return the uses of the last} Uses every object of the list once, recording each. */
    public int useTheWholeListAndRecordIt() {
        int uses = 0;
        for (int i = 0; i < SIZE; i++) {
            uses = useFromTheListAndRecordIt();
        }
        return uses;
    }

    /** {@return the uses of the last} Uses every object of the array once. */
    public int useTheWholeArray() {
        int uses = 0;
        for (int i = 0; i < SIZE; i++) {
            uses = useFromTheArray();
        }
        return uses;
    }

    /** {@return the uses of the last} Uses every object of the list once. */
    public int useTheWholeList() {
        int uses = 0;
        for (int i = 0; i < SIZE; i++) {
            uses = useFromTheList();
        }
        return uses;
    }

    /** {@return the uses} Broken: takes the list's head under a lock the pool never used. */
    public int useTakenUnderAnotherLock() {
        Item item;
        otherLock.lock();
        try {
            item = queue.get(0);
        } finally {
            otherLock.unlock();
        }
        return ++item.uses;
    }

    /** {@return the uses} Broken: takes the list's head under no lock. */
    public int useTakenWithoutTheLock() {
        return ++queue.get(0).uses;
    }
}
