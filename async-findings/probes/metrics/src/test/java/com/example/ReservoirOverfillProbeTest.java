package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.codahale.metrics.ExponentiallyDecayingReservoir;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Upstream reproducer: an ExponentiallyDecayingReservoir of size 4 holds exactly 4 samples once it has seen
 * more than 4 updates. Each round starts a fresh reservoir and 16 threads update it 3 times each, as the first
 * requests through a new Timer or Histogram do.
 */
class ReservoirOverfillProbeTest {
    static final int SIZE = 4;
    static volatile ExponentiallyDecayingReservoir reservoir;
    static final LongAdder above = new LongAdder();
    static final LongAdder below = new LongAdder();
    static final LongAccumulator largest = new LongAccumulator(Math::max, 0);

    @BeforeEachInvocation
    void freshReservoir() {
        reservoir = new ExponentiallyDecayingReservoir(SIZE, 0.015);
    }

    @AsyncTest(threads = 16, invocations = 2000, timeoutMs = 300_000, useVirtualThreads = false)
    void update() {
        for (int i = 0; i < 3; i++) {
            reservoir.update(ThreadLocalRandom.current().nextLong(1000));
        }
    }

    @AfterEachInvocation
    void heldAfterTheRound() {
        int held = reservoir.getSnapshot().size();
        largest.accumulate(held);
        if (held > SIZE) above.increment();
        if (held < SIZE) below.increment();
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT rounds holding more than " + SIZE + "=" + above.sum() + " fewer=" + below.sum()
                + " of 2000, largest=" + largest.get());
        assertEquals("0 above, 0 below", above.sum() + " above, " + below.sum() + " below");
    }
}
