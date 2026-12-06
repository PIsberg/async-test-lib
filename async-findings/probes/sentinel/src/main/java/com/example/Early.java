package com.example;

import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.CircuitBreaker;
import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.EventObserverRegistry;
import java.util.concurrent.atomic.*;

/**
 * Every call fails and the breaker, once open, must stay open for 10 s. Each trial runs a fresh breaker for 50 ms, so any
 * move to half open is early. -Dthreads=8 -Dtrials=500
 */
public final class Early {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 8), trials = Integer.getInteger("trials", 500);
        var halfOpens = new LongAdder();
        EventObserverRegistry.getInstance().addStateChangeObserver("count", (from, to, rule, value) -> {
            if (to == CircuitBreaker.State.HALF_OPEN) halfOpens.increment();
        });
        int early = 0, closedAgain = 0;
        for (int t = 0; t < trials; t++) {
            String resource = "backend";
            Breakers.rule(resource, 1 + t % 2, 10);
            long before = halfOpens.sum();
            long end = System.nanoTime() + 50_000_000L;
            var workers = new Thread[threads];
            for (int w = 0; w < threads; w++) {
                workers[w] = new Thread(() -> {
                    while (System.nanoTime() < end) {
                        var entry = Breakers.enter(resource);
                        if (entry != null) Breakers.fail(entry);
                    }
                });
                workers[w].start();
            }
            for (var worker : workers) worker.join();
            if (halfOpens.sum() > before) early++;
        }
        System.out.println("RESULT threads=" + threads + " trials=" + trials + ": breakers that went half open within 50 ms of a 10 s open window=" + early + " (transitions " + halfOpens + ")");
        System.exit(0);
    }
}
