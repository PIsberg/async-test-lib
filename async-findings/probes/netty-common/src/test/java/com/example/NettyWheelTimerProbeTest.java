package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.netty.util.HashedWheelTimer;
import io.netty.util.Timeout;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants for HashedWheelTimer: every task runs at most once; a task whose cancel() returned true never
 * runs; at the end scheduled == ran + successfully cancelled + returned unprocessed by stop().
 */
class NettyWheelTimerProbeTest {
    private HashedWheelTimer timer;
    private final AtomicInteger scheduled = new AtomicInteger();
    private final AtomicInteger cancelled = new AtomicInteger();
    private final Map<Integer, AtomicInteger> runs = new ConcurrentHashMap<>();
    private final Set<Integer> cancelledIds = ConcurrentHashMap.newKeySet();
    private final AtomicInteger next = new AtomicInteger();

    @BeforeEach
    void setUp() {
        timer = new HashedWheelTimer(1, TimeUnit.MILLISECONDS, 64);
    }

    @AfterEach
    void tearDown() throws Exception {
        Thread.sleep(300);
        Set<Timeout> unprocessed = timer.stop();
        int ran = 0;
        int ranTwice = 0;
        int ranAfterCancel = 0;
        for (Map.Entry<Integer, AtomicInteger> e : runs.entrySet()) {
            ran++;
            if (e.getValue().get() > 1) ranTwice++;
            if (cancelledIds.contains(e.getKey())) ranAfterCancel++;
        }
        assertEquals(0, ranTwice, "tasks that ran more than once");
        assertEquals(0, ranAfterCancel, "tasks that ran although cancel() returned true");
        assertEquals(scheduled.get(), ran + cancelled.get() + unprocessed.size(),
                "scheduled vs ran + cancelled + unprocessed (ran " + ran + ", cancelled " + cancelled + ", unprocessed " + unprocessed.size() + ")");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void scheduleAndCancel() {
        int id = next.incrementAndGet();
        Timeout t = timer.newTimeout(x -> runs.computeIfAbsent(id, k -> new AtomicInteger()).incrementAndGet(),
                ThreadLocalRandom.current().nextInt(3), TimeUnit.MILLISECONDS);
        scheduled.incrementAndGet();
        if (ThreadLocalRandom.current().nextBoolean() && t.cancel()) {
            cancelled.incrementAndGet();
            cancelledIds.add(id);
        }
    }
}
