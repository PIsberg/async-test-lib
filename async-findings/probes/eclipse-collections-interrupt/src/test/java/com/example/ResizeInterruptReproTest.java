package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Plain repro, no agent: threads whose interrupt flag is set grow one map together.
 * A thread that enters ResizeContainer.waitForAllResizers with the flag set gets an
 * InterruptedException from wait(), which is ignored, so the flag is gone afterwards.
 */
class ResizeInterruptReproTest {
    @Test
    void interruptFlagSurvivesConcurrentResize() throws Exception {
        AtomicInteger lost = new AtomicInteger();
        for (int attempt = 0; attempt < 200 && lost.get() == 0; attempt++) {
            var map = org.eclipse.collections.impl.map.mutable.ConcurrentHashMap.<Integer, Integer>newMap(2);
            int threads = 8;
            CyclicBarrier start = new CyclicBarrier(threads);
            Thread[] ts = new Thread[threads];
            for (int t = 0; t < threads; t++) {
                int base = t * 100_000;
                ts[t] = new Thread(() -> {
                    try {
                        start.await();
                    } catch (Exception e) {
                        return;
                    }
                    Thread.currentThread().interrupt();
                    for (int i = 0; i < 20_000; i++) {
                        map.put(base + i, i);
                    }
                    if (!Thread.currentThread().isInterrupted()) {
                        lost.incrementAndGet();
                    }
                });
                ts[t].start();
            }
            for (Thread t : ts) {
                t.join();
            }
        }
        assertEquals(0, lost.get(), "threads whose interrupt flag was cleared by put()");
    }
}
