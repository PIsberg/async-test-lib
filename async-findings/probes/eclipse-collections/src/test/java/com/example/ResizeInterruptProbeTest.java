package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.eclipse.collections.impl.map.mutable.ConcurrentHashMap;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Upstream reproducer: put() keeps the caller's interrupt flag, also when the put has to wait for other
 * threads to finish resizing the table. Each round starts a small map that the threads grow together.
 */
class ResizeInterruptProbeTest {
    static volatile ConcurrentHashMap<Integer, Integer> map;
    static final AtomicInteger slot = new AtomicInteger();
    static final LongAdder threads = new LongAdder();
    static final LongAdder lost = new LongAdder();

    @BeforeEachInvocation
    void smallMap() {
        map = ConcurrentHashMap.newMap(2);
    }

    @AsyncTest(threads = 8, invocations = 100, timeoutMs = 300_000, useVirtualThreads = false)
    void putWhileInterrupted() {
        int base = slot.getAndIncrement() * 100_000;
        Thread.currentThread().interrupt();
        for (int i = 0; i < 20_000; i++) {
            map.put(base + i, i);
        }
        threads.increment();
        if (!Thread.interrupted()) { // reads and clears the flag, so the worker thread is clean for the next round
            lost.increment();
        }
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT interrupted threads that put 20000 keys=" + threads.sum() + " came back with the flag cleared=" + lost.sum());
        assertEquals(0, lost.sum(), "put() calls that cleared the caller's interrupt flag");
    }
}
