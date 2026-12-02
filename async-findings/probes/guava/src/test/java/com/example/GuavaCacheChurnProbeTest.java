package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.SettableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Bounded Guava cache under put/invalidate/invalidateAll churn, and listener callbacks that must fire exactly once. */
class GuavaCacheChurnProbeTest {
    static final int MAX = 32;
    Cache<Integer, Integer> cache;
    final AtomicLong inserted = new AtomicLong();
    final AtomicLong removed = new AtomicLong();
    final AtomicInteger seq = new AtomicInteger();
    final AtomicInteger futures = new AtomicInteger();
    final AtomicInteger callbacks = new AtomicInteger();
    final AtomicInteger transformed = new AtomicInteger();

    @BeforeEach
    void setUp() {
        cache = CacheBuilder.newBuilder().maximumSize(MAX).concurrencyLevel(4)
                .removalListener(n -> removed.incrementAndGet()).build();
    }

    @AfterEach
    void check() {
        cache.cleanUp();
        long size = cache.size();
        System.out.println("PROBE size=" + size + " inserted=" + inserted + " removed=" + removed + " futures=" + futures + " callbacks=" + callbacks + " transformed=" + transformed);
        assertTrue(size <= MAX, "size " + size + " over " + MAX);
        assertEquals(inserted.get(), size + removed.get(), "every entry resident or reported removed once");
        assertEquals(futures.get(), callbacks.get(), "each future's callback fired exactly once");
        assertEquals(futures.get(), transformed.get(), "each transform ran exactly once");
    }

    @AsyncTest(threads = 6, invocations = 200, detectAll = true, timeoutMs = 300_000)
    void body() {
        int k = seq.getAndIncrement();
        cache.put(k, k);
        inserted.incrementAndGet();
        if (k % 17 == 0) cache.invalidate(k - 5);
        cache.getIfPresent(k - 2);
        SettableFuture<Integer> f = SettableFuture.create();
        futures.incrementAndGet();
        ListenableFuture<Integer> t = Futures.transform(f, x -> { transformed.incrementAndGet(); return x + 1; }, MoreExecutors.directExecutor());
        Futures.addCallback(t, new FutureCallback<Integer>() {
            public void onSuccess(Integer r) { callbacks.incrementAndGet(); }
            public void onFailure(Throwable e) { callbacks.incrementAndGet(); }
        }, MoreExecutors.directExecutor());
        Thread th = new Thread(() -> f.set(k));
        th.start();
        try { th.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
