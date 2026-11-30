package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.netflix.spectator.api.Counter;
import com.netflix.spectator.api.DefaultRegistry;
import com.netflix.spectator.api.DistributionSummary;
import com.netflix.spectator.api.Registry;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants for a Spectator DefaultRegistry: get-or-create counters on 16 tagged ids lose no increment; a
 * distribution summary counts every record.
 */
class SpectatorRegistryProbeTest {
    private Registry registry;
    private final AtomicInteger incs = new AtomicInteger();
    private final AtomicInteger records = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        registry = new DefaultRegistry();
    }

    @AfterEach
    void tearDown() {
        long total = 0;
        for (int i = 0; i < 16; i++) total += registry.counter("probe.count", "k", "v" + i).count();
        long n = registry.distributionSummary("probe.sizes").count();
        assertEquals(0, errors.get(), "calls that threw");
        assertEquals(incs.get(), total, "counter increments");
        assertEquals(records.get(), n, "distribution summary records");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void update() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        try {
            Counter c = registry.counter("probe.count", "k", "v" + r.nextInt(16));
            c.increment();
            incs.incrementAndGet();
            DistributionSummary d = registry.distributionSummary("probe.sizes");
            d.record(r.nextInt(1000));
            records.incrementAndGet();
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            e.printStackTrace();
        }
    }
}
