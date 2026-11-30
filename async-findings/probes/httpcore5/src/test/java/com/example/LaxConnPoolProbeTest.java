package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.io.ModalCloseable;
import org.apache.hc.core5.pool.*;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants for an HttpCore 5 connection pool (LaxConnPool: 2 per route, no total limit, two routes): an entry is never leased to
 * two callers at once; per-route and total leases stay within their limits; nothing stays leased at the end;
 * no more connections are created than the limits allow to be alive at once.
 */
class LaxConnPoolProbeTest {
    static final class Conn implements ModalCloseable {
        static final AtomicInteger OPEN = new AtomicInteger();
        static final AtomicInteger MAX_OPEN = new AtomicInteger();
        private final AtomicInteger closed = new AtomicInteger();
        Conn() { MAX_OPEN.accumulateAndGet(OPEN.incrementAndGet(), Math::max); }
        @Override public void close(CloseMode mode) { if (closed.getAndIncrement() == 0) OPEN.decrementAndGet(); }
        @Override public void close() { close(CloseMode.GRACEFUL); }
    }

    private ManagedConnPool<String, Conn> pool;
    private final Set<Object> leasedEntries = ConcurrentHashMap.newKeySet();
    private final Map<String, AtomicInteger> perRoute = new ConcurrentHashMap<>();
    private final AtomicInteger total = new AtomicInteger();
    private final AtomicInteger maxTotal = new AtomicInteger();
    private final AtomicInteger maxRoute = new AtomicInteger();
    private final AtomicInteger doubleLeases = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        Conn.OPEN.set(0);
        Conn.MAX_OPEN.set(0);
        pool = new LaxConnPool<>(2, TimeValue.NEG_ONE_MILLISECOND, PoolReusePolicy.LIFO, null);
        perRoute.put("a", new AtomicInteger());
        perRoute.put("b", new AtomicInteger());
    }

    @AfterEach
    void tearDown() {
        PoolStats stats = pool.getTotalStats();
        int leasedAtEnd = stats.getLeased();
        int pending = stats.getPending();
        pool.close(CloseMode.IMMEDIATE);
        assertEquals(0, errors.get(), "lease/release calls that threw");
        assertEquals(0, doubleLeases.get(), "an entry leased to two callers at once");
        assertTrue(maxRoute.get() <= 2, "leased on one route at once: " + maxRoute.get());
        assertTrue(maxTotal.get() <= 4, "leased in total at once: " + maxTotal.get());
        assertEquals(0, leasedAtEnd, "entries still leased at the end");
        assertEquals(0, pending, "lease requests still pending at the end");
        assertTrue(Conn.MAX_OPEN.get() <= 4, "connections open at once: " + Conn.MAX_OPEN.get());
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void leaseUseRelease() {
        String route = ThreadLocalRandom.current().nextBoolean() ? "a" : "b";
        try {
            Future<PoolEntry<String, Conn>> f = pool.lease(route, null, Timeout.ofSeconds(30), null);
            PoolEntry<String, Conn> e = f.get(30, TimeUnit.SECONDS);
            if (!leasedEntries.add(e)) doubleLeases.incrementAndGet();
            maxRoute.accumulateAndGet(perRoute.get(route).incrementAndGet(), Math::max);
            maxTotal.accumulateAndGet(total.incrementAndGet(), Math::max);
            if (!e.hasConnection()) e.assignConnection(new Conn());
            Thread.onSpinWait();
            boolean reusable = ThreadLocalRandom.current().nextInt(5) != 0;
            if (!reusable) e.discardConnection(CloseMode.IMMEDIATE);
            total.decrementAndGet();
            perRoute.get(route).decrementAndGet();
            leasedEntries.remove(e);
            pool.release(e, reusable);
        } catch (Throwable t) {
            errors.incrementAndGet();
            t.printStackTrace();
        }
    }
}
