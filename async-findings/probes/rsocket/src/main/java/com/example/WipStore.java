package com.example;

import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;

/**
 * The guard of rsocket-java's InMemoryResumableFramesStore, reduced: a work-in-progress count in the low bits of a
 * volatile long. The caller that raises it from zero owns the plain fields until it brings it back to zero.
 */
public final class WipStore {
    private static final long WIP = 0xFFFF_FFFFL;
    private static final AtomicLongFieldUpdater<WipStore> STATE = AtomicLongFieldUpdater.newUpdater(WipStore.class, "state");
    private volatile long state;

    private final ConcurrentLinkedQueue<Integer> incoming = new ConcurrentLinkedQueue<>();
    private final ArrayDeque<Integer> cache = new ArrayDeque<>();
    private int cacheSize;
    /** Evidence that the drain is exclusive: raised to 2 only if two threads are in it at once. */
    public final AtomicInteger inside = new AtomicInteger(), overlaps = new AtomicInteger();

    public void add(int value) {
        incoming.offer(value);
        long previous;
        do {
            previous = state;
        } while (!STATE.compareAndSet(this, previous, previous + 1));
        if ((previous & WIP) > 0) return;
        drain(previous + 1);
    }

    private void drain(long expected) {
        while (true) {
            if (inside.incrementAndGet() > 1) overlaps.incrementAndGet();
            for (Integer v; (v = incoming.poll()) != null; ) {
                if (cacheSize >= 64) {
                    cache.poll();
                    cacheSize--;
                }
                cache.offer(v);
                cacheSize++;
            }
            inside.decrementAndGet();
            expected = done(expected);
            if ((expected & WIP) == 0) return;
        }
    }

    private long done(long expected) {
        while (true) {
            long current = state;
            if (current != expected) return current;
            long next = current & ~WIP;
            if (STATE.compareAndSet(this, current, next)) return next;
        }
    }
}
