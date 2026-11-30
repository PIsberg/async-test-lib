package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jctools.queues.MpmcArrayQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariant: every offered value is polled at most once, and offered == polled + left in the queue. */
class MpmcQueueProbeTest {
    private MpmcArrayQueue<Integer> queue;
    private final AtomicInteger next = new AtomicInteger();
    private final AtomicInteger offered = new AtomicInteger();
    private final Set<Integer> polled = ConcurrentHashMap.newKeySet();
    private final AtomicInteger duplicates = new AtomicInteger();

    @BeforeEach
    void setUp() {
        queue = new MpmcArrayQueue<>(8);
    }

    @AfterEach
    void tearDown() {
        assertEquals(0, duplicates.get(), "a value was polled twice");
        int left = 0;
        Integer v;
        while ((v = queue.poll()) != null) {
            assertTrue(polled.add(v), "value left in queue was already polled: " + v);
            left++;
        }
        assertEquals(offered.get(), polled.size(), "offered vs polled (left in queue " + left + ")");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void offerAndPollLoseNothing() {
        int v = next.incrementAndGet();
        if (queue.offer(v)) {
            offered.incrementAndGet();
        }
        Integer got = queue.poll();
        if (got != null && !polled.add(got)) {
            duplicates.incrementAndGet();
        }
    }
}
