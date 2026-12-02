package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.collections4.QueueUtils;
import org.apache.commons.collections4.map.LazyMap;
import org.apache.commons.collections4.map.StaticBucketMap;
import org.apache.commons.collections4.queue.CircularFifoQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** The classes documented thread-safe: StaticBucketMap, and a synchronized LazyMap whose factory must run once per key. */
class Collections4ProbeTest {
    StaticBucketMap<Integer, String> bucket;
    Map<Integer, Object> lazy;
    Queue<Integer> queue;
    final AtomicInteger factoryCalls = new AtomicInteger();
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        bucket = new StaticBucketMap<>(17);
        lazy = MapUtils.synchronizedMap(LazyMap.lazyMap(new java.util.HashMap<Integer, Object>(), k -> { factoryCalls.incrementAndGet(); return new Object(); }));
        queue = QueueUtils.synchronizedQueue(new CircularFifoQueue<>(64));
    }

    @AfterEach
    void check() {
        int n = bodies.get();
        System.out.println("PROBE bodies=" + n + " bucketSize=" + bucket.size() + " lazySize=" + lazy.size() + " factoryCalls=" + factoryCalls
                + " queueSize=" + queue.size() + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, errors.get(), "a call threw");
        assertEquals(0, wrong.get(), "a read returned a wrong value");
        assertEquals(n / 2, bucket.size(), "StaticBucketMap size after n puts and n/2 removes");
        assertEquals(lazy.size(), factoryCalls.get(), "LazyMap factory ran more than once for a key");
        assertEquals(64, queue.size(), "circular queue lost or gained elements");
    }

    @AsyncTest(threads = 6, invocations = 200, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            bucket.put(n, "v" + n);
            if (!("v" + n).equals(bucket.get(n))) wrong.incrementAndGet();
            if (n % 2 == 0 && !("v" + n).equals(bucket.remove(n))) wrong.incrementAndGet();
            Object a = lazy.get(n % 16);
            if (a != lazy.get(n % 16)) wrong.incrementAndGet();
            queue.add(n);
        } catch (Throwable e) {
            errors.incrementAndGet();
            if (errors.get() < 4) System.out.println("PROBE error " + e);
        }
    }
}
