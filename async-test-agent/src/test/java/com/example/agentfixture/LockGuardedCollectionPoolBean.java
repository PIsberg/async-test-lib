package com.example.agentfixture;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Pools that keep their one object in a plain list or map, used only under one lock (#1752). Each
 * method takes the object under the lock, uses it, and puts it back under the lock, and returns
 * how often it was used. Apache HttpClient 4's {@code AbstractConnPool} keeps its free entries in
 * a {@code LinkedList} this way.
 */
public class LockGuardedCollectionPoolBean {

    /** A pooled object. */
    public static class Item {
        public int uses;
    }

    private final Lock lock = new ReentrantLock();
    private final Lock otherLock = new ReentrantLock();

    private final List<Item> list = new ArrayList<>(List.of(new Item()));
    private final LinkedList<Item> linked = new LinkedList<>(List.of(new Item()));
    private final Map<String, Item> map = new HashMap<>(Map.of("only", new Item()));
    private final Map<String, Item> concurrent = new ConcurrentHashMap<>(Map.of("only", new Item()));

    /** {@return the uses} {@code remove(int)} and {@code add(int, E)} under the lock. */
    public int useFromTheList() {
        Item item;
        lock.lock();
        try {
            item = list.remove(list.size() - 1);
        } finally {
            lock.unlock();
        }
        int uses = ++item.uses;
        lock.lock();
        try {
            list.add(0, item);
        } finally {
            lock.unlock();
        }
        return uses;
    }

    /** {@return the uses} The same under the list's own monitor, put back with {@code add}. */
    public int useFromTheListUnderItsMonitor() {
        Item item;
        synchronized (list) {
            item = list.remove(0);
        }
        int uses = ++item.uses;
        synchronized (list) {
            list.add(item);
        }
        return uses;
    }

    /** {@return the uses} Taken through the iterator, which removes it, and put back with {@code add}. */
    public int useThroughTheIterator() {
        Item item;
        lock.lock();
        try {
            Iterator<Item> it = linked.iterator();
            item = it.next();
            it.remove();
        } finally {
            lock.unlock();
        }
        int uses = ++item.uses;
        lock.lock();
        try {
            linked.add(item);
        } finally {
            lock.unlock();
        }
        return uses;
    }

    /**
     * {@return the uses} Taken through the iterator and put back at the head with {@code addFirst},
     * as Apache HttpClient 4's {@code RouteSpecificPool} does.
     */
    public int useLikeHttpClient4() {
        Item item;
        lock.lock();
        try {
            Iterator<Item> it = linked.iterator();
            item = it.next();
            it.remove();
        } finally {
            lock.unlock();
        }
        int uses = ++item.uses;
        lock.lock();
        try {
            linked.addFirst(item);
        } finally {
            lock.unlock();
        }
        return uses;
    }

    /** {@return the uses} Taken with {@code get}, which leaves it in the list, under the lock. */
    public int useInPlace() {
        lock.lock();
        try {
            return ++list.get(0).uses;
        } finally {
            lock.unlock();
        }
    }

    /** {@return the uses} {@code remove} and {@code put} by key under the lock. */
    public int useFromTheMap() {
        Item item;
        lock.lock();
        try {
            item = map.remove("only");
        } finally {
            lock.unlock();
        }
        int uses = ++item.uses;
        lock.lock();
        try {
            map.put("only", item);
        } finally {
            lock.unlock();
        }
        return uses;
    }

    /** {@return the uses} Taken as the first of {@code values()}, as an LRU cache evicts, and put back by {@code computeIfAbsent}. */
    public int useFromTheValuesOfTheMap() {
        Item item;
        lock.lock();
        try {
            Iterator<Item> it = map.values().iterator();
            item = it.next();
            it.remove();
        } finally {
            lock.unlock();
        }
        int uses = ++item.uses;
        lock.lock();
        try {
            map.computeIfAbsent("only", key -> item);
        } finally {
            lock.unlock();
        }
        return uses;
    }

    /** {@return the uses} Everything drained into a batch under the lock, and put back with {@code addAll}. */
    public int useTheDrainedBatch() {
        List<Item> batch = new ArrayList<>();
        lock.lock();
        try {
            batch.addAll(list);
            list.clear();
        } finally {
            lock.unlock();
        }
        int uses = 0;
        for (Item item : batch) {
            uses = ++item.uses;
        }
        lock.lock();
        try {
            list.addAll(batch);
        } finally {
            lock.unlock();
        }
        return uses;
    }

    /** {@return the uses} Swapped out of a {@code ConcurrentHashMap} by the {@code put} of the next one, under no lock. */
    public int useTheOneThatPutReplaced() {
        Item item = concurrent.put("only", new Item());
        int uses = ++item.uses;
        concurrent.put("only", item);
        return uses;
    }

    /** {@return the uses} Broken: taken out of {@code values()} under no lock. */
    public int useFromTheValuesWithoutTheLock() {
        return ++map.values().iterator().next().uses;
    }

    /** {@return the uses} Broken: takes the object under a lock the last owner never held. */
    public int useTakenUnderAnotherLock() {
        Item item;
        otherLock.lock();
        try {
            item = list.get(0);
        } finally {
            otherLock.unlock();
        }
        return ++item.uses;
    }

    /** {@return the uses} Broken: takes the object under no lock. */
    public int useTakenWithoutTheLock() {
        return ++list.get(0).uses;
    }

    /** {@return the uses} Broken: goes on using the object after giving it back. */
    public int useAfterGivingItBack() {
        Item item;
        lock.lock();
        try {
            item = list.remove(list.size() - 1);
        } finally {
            lock.unlock();
        }
        item.uses++;
        lock.lock();
        try {
            list.add(item);
        } finally {
            lock.unlock();
        }
        return ++item.uses;
    }
}
