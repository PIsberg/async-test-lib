package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.datasketches.theta.CompactThetaSketch;
import org.apache.datasketches.theta.UpdatableThetaSketch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** The shared sketch is read, and compacted, while it is written. Reads must not throw and never exceed the keys fed so far. */
class ThetaReadWhileWriteProbeTest {
    private UpdatableThetaSketch shared;
    private ThreadLocal<UpdatableThetaSketch> local;
    private final AtomicLong next = new AtomicLong();
    private final AtomicInteger errors = new AtomicInteger();
    private final AtomicInteger overshoot = new AtomicInteger();
    private final AtomicInteger n = new AtomicInteger();

    @BeforeEach
    void setUp() {
        shared = UpdatableThetaSketch.builder().setNominalEntries(1 << 15).buildShared();
        local = ThreadLocal.withInitial(() -> UpdatableThetaSketch.builder().setNominalEntries(1 << 15).buildLocal(shared));
    }

    @AfterEach
    void check() {
        System.out.println("PROBE errors=" + errors.get() + " overshoot=" + overshoot.get() + " fed=" + next.get() + " estimate=" + shared.getEstimate());
        assertEquals(0, errors.get(), "reads that threw");
        assertEquals(0, overshoot.get(), "reads that reported more distinct keys than were ever fed");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void writeAndRead() {
        UpdatableThetaSketch l = local.get();
        for (int i = 0; i < 8; i++) {
            l.update(next.getAndIncrement());
        }
        if (n.incrementAndGet() % 2 == 0) {
            try {
                long fedBefore = next.get();
                CompactThetaSketch c = shared.compact();
                double e = c.getEstimate();
                if (e > fedBefore + 6 * 8 + 0.5) overshoot.incrementAndGet();
                shared.getEstimate();
            } catch (Throwable t) {
                errors.incrementAndGet();
                System.out.println("PROBE-EXC " + t);
            }
        }
    }
}
