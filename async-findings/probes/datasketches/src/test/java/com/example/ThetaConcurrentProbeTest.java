package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicLong;
import org.apache.datasketches.theta.UpdatableThetaSketch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * A shared concurrent theta sketch with one local buffer per thread. Every key is distinct and the total stays
 * under the nominal entries, so the sketch is in exact mode: the estimate must equal the number of keys fed.
 */
class ThetaConcurrentProbeTest {
    private UpdatableThetaSketch shared;
    private ThreadLocal<UpdatableThetaSketch> local;
    private final AtomicLong next = new AtomicLong();

    @BeforeEach
    void setUp() {
        shared = UpdatableThetaSketch.builder().setNominalEntries(1 << 15).buildShared();
        local = ThreadLocal.withInitial(() -> UpdatableThetaSketch.builder().setNominalEntries(1 << 15).buildLocal(shared));
        next.set(0);
    }

    @AfterEach
    void check() {
        // The local buffers propagate in the background; the shared sketch is the authority.
        long fed = next.get();
        double est = shared.getEstimate();
        for (int i = 0; i < 50 && (long) est != fed; i++) {
            try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            est = shared.getEstimate();
        }
        System.out.println("PROBE fed=" + fed + " estimate=" + est);
        assertEquals(fed, (long) est, "distinct keys fed vs shared estimate");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void feed() {
        UpdatableThetaSketch l = local.get();
        for (int i = 0; i < 8; i++) {
            l.update(next.getAndIncrement());
        }
    }
}
