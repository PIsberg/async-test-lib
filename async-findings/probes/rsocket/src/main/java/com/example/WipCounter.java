package com.example;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/** The textbook form of the same guard: getAndIncrement claims the drain, decrementAndGet gives it up. */
public final class WipCounter {
    private final AtomicInteger wip = new AtomicInteger();
    private final ConcurrentLinkedQueue<Integer> incoming = new ConcurrentLinkedQueue<>();
    private int total;
    public final AtomicInteger inside = new AtomicInteger(), overlaps = new AtomicInteger();

    public void add(int value) {
        incoming.offer(value);
        if (wip.getAndIncrement() != 0) return;
        do {
            if (inside.incrementAndGet() > 1) overlaps.incrementAndGet();
            Integer v = incoming.poll();
            if (total < 1000) total = total + v;
            else total = 0;
            inside.decrementAndGet();
        } while (wip.decrementAndGet() != 0);
    }
}
