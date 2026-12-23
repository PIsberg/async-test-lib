package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import org.apache.datasketches.theta.UpdatableThetaSketch;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Upstream reproducer: the concurrent shared theta sketch "can serve queries at any time", so compact() on it
 * must not throw while local sketches propagate into it. Each round builds a fresh shared sketch; every thread
 * updates its own local sketch and every second thread also compacts the shared one. A compact sketch may
 * lag the updates but never holds more entries than distinct keys were fed.
 */
class CompactWhileUpdatingProbeTest {
    static volatile UpdatableThetaSketch shared;
    static volatile ThreadLocal<UpdatableThetaSketch> local;
    static final AtomicLong next = new AtomicLong();
    static final AtomicInteger order = new AtomicInteger();
    static final LongAdder compacts = new LongAdder();
    static final LongAdder threw = new LongAdder();
    static final LongAdder overcount = new LongAdder();
    static volatile String first;

    @BeforeEachInvocation
    void freshSketch() {
        UpdatableThetaSketch s = UpdatableThetaSketch.builder().setNominalEntries(1 << 15).buildShared();
        next.set(0);
        local = ThreadLocal.withInitial(() -> UpdatableThetaSketch.builder().setNominalEntries(1 << 15).buildLocal(s));
        shared = s;
    }

    @AsyncTest(threads = 6, invocations = 300, timeoutMs = 300_000, useVirtualThreads = false)
    void updateAndCompact() {
        UpdatableThetaSketch mine = local.get();
        boolean reader = order.incrementAndGet() % 2 == 0;
        for (int i = 0; i < 64; i++) {
            mine.update(next.getAndIncrement());
            if (reader && i % 8 == 0) {
                compacts.increment();
                try {
                    int retained = shared.compact().getRetainedEntries();
                    if (retained > next.get()) overcount.increment(); // more entries than distinct keys fed so far
                } catch (RuntimeException e) {
                    threw.increment();
                    if (first == null) first = String.valueOf(e);
                }
            }
        }
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT compact() calls=" + compacts.sum() + " threw=" + threw.sum() + " more entries than keys fed=" + overcount.sum() + " first=" + first);
        assertEquals("0 threw, 0 overcounted", threw.sum() + " threw, " + overcount.sum() + " overcounted");
    }
}
