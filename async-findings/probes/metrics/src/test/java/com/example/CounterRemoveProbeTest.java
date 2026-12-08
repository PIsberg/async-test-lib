package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.codahale.metrics.MetricRegistry;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Upstream reproducer: counter(name) never reports "already used for a different type of metric" when only
 * counters are ever registered under that name, while other threads remove the same names.
 */
class CounterRemoveProbeTest {
    static final MetricRegistry registry = new MetricRegistry();
    static final LongAdder calls = new LongAdder();
    static final LongAdder threw = new LongAdder();
    static volatile String first;

    @AsyncTest(threads = 8, invocations = 500, timeoutMs = 300_000, useVirtualThreads = false)
    void counterWhileRemoving() {
        for (int i = 0; i < 20; i++) {
            String name = "c" + ThreadLocalRandom.current().nextInt(4);
            if (ThreadLocalRandom.current().nextInt(3) == 0) {
                registry.remove(name);
                continue;
            }
            calls.increment();
            try {
                registry.counter(name).inc();
            } catch (IllegalArgumentException e) {
                threw.increment();
                if (first == null) first = e.getMessage();
            }
        }
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT counter() calls=" + calls.sum() + " threw=" + threw.sum() + " first=" + first);
        assertEquals(0, threw.sum(), "counter(name) calls that threw although only counters use the name");
    }
}
