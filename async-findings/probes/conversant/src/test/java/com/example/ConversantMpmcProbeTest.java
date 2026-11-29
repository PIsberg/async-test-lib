package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.conversantmedia.util.concurrent.DisruptorBlockingQueue;
import com.conversantmedia.util.concurrent.MultithreadConcurrentQueue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariant (both queues): no value polled twice, offered == polled + left. */
class ConversantMpmcProbeTest {
    private MultithreadConcurrentQueue<Integer> mpmc;
    private DisruptorBlockingQueue<Integer> dbq;
    private final AtomicInteger next = new AtomicInteger();
    private final AtomicInteger offeredA = new AtomicInteger();
    private final AtomicInteger offeredB = new AtomicInteger();
    private final Set<Integer> polledA = ConcurrentHashMap.newKeySet();
    private final Set<Integer> polledB = ConcurrentHashMap.newKeySet();
    private final AtomicInteger dupA = new AtomicInteger();
    private final AtomicInteger dupB = new AtomicInteger();

    @BeforeEach
    void setUp() {
        mpmc = new MultithreadConcurrentQueue<>(8);
        dbq = new DisruptorBlockingQueue<>(8);
    }

    private static void drain(java.util.function.Supplier<Integer> q, Set<Integer> polled, AtomicInteger offered, AtomicInteger dup, String name) {
        assertEquals(0, dup.get(), name + ": a value was polled twice");
        Integer v;
        while ((v = q.get()) != null) {
            assertTrue(polled.add(v), name + ": value left in queue was already polled: " + v);
        }
        assertEquals(offered.get(), polled.size(), name + ": offered vs polled");
    }

    @AfterEach
    void tearDown() {
        drain(mpmc::poll, polledA, offeredA, dupA, "MultithreadConcurrentQueue");
        drain(dbq::poll, polledB, offeredB, dupB, "DisruptorBlockingQueue");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void offerAndPollLoseNothing() {
        int v = next.incrementAndGet();
        if (mpmc.offer(v)) offeredA.incrementAndGet();
        Integer a = mpmc.poll();
        if (a != null && !polledA.add(a)) dupA.incrementAndGet();
        if (dbq.offer(v)) offeredB.incrementAndGet();
        Integer b = dbq.poll();
        if (b != null && !polledB.add(b)) dupB.incrementAndGet();
    }
}
