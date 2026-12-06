package com.example;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.retry.RetryCallback;
import org.springframework.retry.RecoveryCallback;
import org.springframework.retry.policy.CircuitBreakerRetryPolicy;
import org.springframework.retry.policy.SimpleRetryPolicy;
import org.springframework.retry.support.DefaultRetryState;
import org.springframework.retry.support.RetryTemplate;

/**
 * A stateful circuit breaker (CircuitBreakerRetryPolicy, 3 attempts, open timeout 2 s, reset timeout 100 ms) shared
 * by threads that all call the same key against a service that fails. Once open, the callback must not run until the
 * reset timeout ends. Counts callback runs while the breaker should have been open. {@code -Dthreads=16}
 */
public final class Breaker {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Integer.getInteger("threads", 16), Integer.getInteger("rounds", 200)));
        System.exit(0);
    }

    public static String run(int threads, int rounds) throws Exception {
        var pool = Executors.newFixedThreadPool(threads);
        var npeShown = new java.util.concurrent.atomic.AtomicBoolean();
        var runsWhileOpen = new LongAdder();
        var recovered = new LongAdder();
        var other = new java.util.concurrent.ConcurrentHashMap<String, LongAdder>();
        var worstCase = new java.util.concurrent.atomic.AtomicLong();
        for (int round = 0; round < rounds; round++) {
            var policy = new CircuitBreakerRetryPolicy(new SimpleRetryPolicy(3));
            policy.setOpenTimeout(2000);
            policy.setResetTimeout(100);
            var template = new RetryTemplate();
            template.setRetryPolicy(policy);
            var runs = new LongAdder();
            var open = new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE);
            var latch = new CountDownLatch(threads);
            for (int t = 0; t < threads; t++) {
                pool.execute(() -> {
                    try {
                        for (int i = 0; i < 20; i++) {
                            try {
                                template.execute((RetryCallback<String, RuntimeException>) ctx -> {
                                    runs.increment();
                                    throw new IllegalStateException("down");
                                }, (RecoveryCallback<String>) ctx -> {
                                    recovered.increment();
                                    return "fallback";
                                }, new DefaultRetryState("service"));
                            } catch (IllegalStateException expected) {
                                // below the attempt limit the exception is rethrown
                            }
                        }
                    } catch (Throwable e) {
                        if (e instanceof NullPointerException && npeShown.compareAndSet(false, true)) e.printStackTrace(System.out);
                        other.computeIfAbsent(e.getClass().getSimpleName(), k -> new LongAdder()).increment();
                    } finally {
                        latch.countDown();
                    }
                });
            }
            latch.await(60, TimeUnit.SECONDS);
            worstCase.accumulateAndGet(runs.sum(), Math::max);
            if (runs.sum() > 3) runsWhileOpen.add(runs.sum() - 3);
        }
        pool.shutdownNow();
        var o = new TreeMap<String, Long>();
        other.forEach((k, v) -> o.put(k, v.sum()));
        return rounds + " rounds x " + threads + " threads x 20 calls, max 3 attempts, breaker opens for 2 s: callback runs beyond the 3 allowed, summed " + runsWhileOpen + ", worst round " + worstCase.get()
                + ", recovered " + recovered + ", other exceptions " + o;
    }
}
