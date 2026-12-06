package com.example;

import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.pattern.CircuitBreaker;
import org.apache.pekko.pattern.CircuitBreakerOpenException;

/**
 * A CircuitBreaker opened by failures, then hit by many threads at once when the reset timeout ends. Only one call
 * may run in half-open state; the rest must fail fast. Counts how many calls ran the protected body per round.
 * {@code -Drounds=300 -Dthreads=16}
 */
public final class Breaker {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Integer.getInteger("rounds", 300), Integer.getInteger("threads", 16)));
        System.exit(0);
    }

    public static String run(int rounds, int threads) throws Exception {
        var system = ActorSystem.create("probe");
        var pool = Executors.newFixedThreadPool(threads);
        var perRound = new ConcurrentHashMap<Integer, LongAdder>();
        var errors = new ConcurrentHashMap<String, LongAdder>();
        try {
            for (int round = 0; round < rounds; round++) {
                var breaker = new CircuitBreaker(system.dispatcher(), system.scheduler(), 1, Duration.ofSeconds(5), Duration.ofMillis(30));
                try {
                    breaker.callWithSyncCircuitBreaker(() -> {
                        throw new IllegalStateException("fail");
                    });
                } catch (IllegalStateException expected) {
                    // opens the breaker
                }
                Thread.sleep(Long.getLong("wait", 150));
                var ran = new AtomicInteger();
                var start = new CountDownLatch(1);
                var done = new CountDownLatch(threads);
                for (int t = 0; t < threads; t++) {
                    pool.execute(() -> {
                        try {
                            start.await();
                            breaker.callWithSyncCircuitBreaker(() -> {
                                ran.incrementAndGet();
                                try {
                                    Thread.sleep(5);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                return "ok";
                            });
                        } catch (CircuitBreakerOpenException open) {
                            // fast failure, expected
                        } catch (Exception e) {
                            errors.computeIfAbsent(e.getClass().getSimpleName(), k -> new LongAdder()).increment();
                        } finally {
                            done.countDown();
                        }
                    });
                }
                start.countDown();
                done.await(10, TimeUnit.SECONDS);
                perRound.computeIfAbsent(ran.get(), k -> new LongAdder()).increment();
            }
        } finally {
            pool.shutdownNow();
            system.terminate();
        }
        var shown = new TreeMap<Integer, Long>();
        perRound.forEach((k, v) -> shown.put(k, v.sum()));
        var err = new TreeMap<String, Long>();
        errors.forEach((k, v) -> err.put(k, v.sum()));
        return rounds + " rounds, " + threads + " threads at the end of the reset timeout; calls that ran the body per round -> rounds: " + shown + ", other errors " + err;
    }
}
