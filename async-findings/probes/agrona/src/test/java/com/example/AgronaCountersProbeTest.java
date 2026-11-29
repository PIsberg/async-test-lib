package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.agrona.concurrent.AtomicBuffer;
import org.agrona.concurrent.ManyToManyConcurrentArrayQueue;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.AtomicCounter;
import org.agrona.concurrent.status.ConcurrentCountersManager;
import org.agrona.concurrent.status.CountersReader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants: ConcurrentCountersManager (64 slots, ids reused at once) never hands one counter id to two holders,
 * every counter starts at 0 and counts its own increments; ManyToManyConcurrentArrayQueue(8) loses and
 * duplicates nothing.
 */
class AgronaCountersProbeTest {
    private ConcurrentCountersManager counters;
    private ManyToManyConcurrentArrayQueue<Integer> queue;
    private final Set<Integer> held = ConcurrentHashMap.newKeySet();
    private final AtomicInteger doubleHolds = new AtomicInteger();
    private final AtomicInteger dirty = new AtomicInteger();
    private final AtomicInteger miscount = new AtomicInteger();
    private final AtomicInteger next = new AtomicInteger();
    private final AtomicInteger offered = new AtomicInteger();
    private final Set<Integer> polled = ConcurrentHashMap.newKeySet();
    private final AtomicInteger dupPolls = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        int n = 64;
        AtomicBuffer meta = new UnsafeBuffer(ByteBuffer.allocateDirect(n * CountersReader.METADATA_LENGTH));
        AtomicBuffer values = new UnsafeBuffer(ByteBuffer.allocateDirect(n * CountersReader.COUNTER_LENGTH));
        counters = new ConcurrentCountersManager(meta, values);
        queue = new ManyToManyConcurrentArrayQueue<>(8);
    }

    @AfterEach
    void tearDown() {
        Integer v;
        while ((v = queue.poll()) != null) if (!polled.add(v)) dupPolls.incrementAndGet();
        assertEquals(0, errors.get(), "calls that threw");
        assertEquals(0, doubleHolds.get(), "a counter id held by two holders at once");
        assertEquals(0, dirty.get(), "a new counter that did not start at 0");
        assertEquals(0, miscount.get(), "a counter that did not hold its holder's increments");
        assertEquals(0, dupPolls.get(), "a queue value polled twice");
        assertEquals(offered.get(), polled.size(), "queue values offered vs polled");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void allocateCountFree() {
        try {
            AtomicCounter c = counters.newCounter("probe");
            int id = c.id();
            if (!held.add(id)) doubleHolds.incrementAndGet();
            if (c.get() != 0) dirty.incrementAndGet();
            c.increment();
            c.increment();
            if (c.get() != 2) miscount.incrementAndGet();
            held.remove(id);
            c.close();
            int x = next.incrementAndGet();
            if (queue.offer(x)) offered.incrementAndGet();
            Integer p = queue.poll();
            if (p != null && !polled.add(p)) dupPolls.incrementAndGet();
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            e.printStackTrace();
        }
    }
}
