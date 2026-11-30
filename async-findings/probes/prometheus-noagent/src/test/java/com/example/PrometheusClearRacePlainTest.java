package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.prometheus.metrics.core.metrics.Counter;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Plain repro, no agent: threads race inc() against clear() on fresh counters, then one more inc() must show. */
class PrometheusClearRacePlainTest {
    @Test
    void incAfterClearRaceIsVisible() throws Exception {
        AtomicInteger broken = new AtomicInteger();
        int attempts = 2000;
        for (int a = 0; a < attempts; a++) {
            Counter counter = Counter.builder().name("plain_probe_total").build();
            int threads = 4;
            CyclicBarrier start = new CyclicBarrier(threads);
            Thread[] ts = new Thread[threads];
            for (int t = 0; t < threads; t++) {
                boolean clearer = t == 0;
                ts[t] = new Thread(() -> {
                    try { start.await(); } catch (Exception e) { return; }
                    for (int i = 0; i < 50; i++) {
                        if (clearer) counter.clear(); else counter.inc();
                    }
                });
                ts[t].start();
            }
            for (Thread t : ts) t.join();
            double before = counter.collect().getDataPoints().get(0).getValue();
            counter.inc();
            double after = counter.collect().getDataPoints().get(0).getValue();
            if (after != before + 1) broken.incrementAndGet();
        }
        assertEquals(0, broken.get(), "counters (of 2000) where a later inc() was lost");
    }
}
