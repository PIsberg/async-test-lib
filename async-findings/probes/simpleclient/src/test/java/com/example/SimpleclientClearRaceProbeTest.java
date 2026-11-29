package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.prometheus.client.Counter;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** The legacy simpleclient's version of the 1.x clear() race: after any mix of inc() and clear(), one more inc() must be visible, and inc() must never throw. */
class SimpleclientClearRaceProbeTest {
    private Counter counter;
    private final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        counter = Counter.build().name("legacy_clear_probe_total").help("probe").create();
    }

    private double value() {
        return counter.collect().get(0).samples.stream().filter(s -> s.name.endsWith("_total")).mapToDouble(s -> s.value).sum();
    }

    @AfterEach
    void tearDown() {
        double before = value();
        counter.inc();
        double after = value();
        assertEquals(0, errors.get(), "inc()/clear() calls that threw");
        assertEquals(before + 1, after, 0.0, "an inc() after the run is not visible in collect()");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void incAndClear() {
        try {
            if (ThreadLocalRandom.current().nextInt(8) == 0) counter.clear(); else counter.inc();
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            e.printStackTrace();
        }
    }
}
