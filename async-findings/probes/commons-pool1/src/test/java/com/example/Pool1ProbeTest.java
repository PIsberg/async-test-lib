package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.pool.BasePoolableObjectFactory;
import org.apache.commons.pool.impl.GenericObjectPool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** The 1.x GenericObjectPool (maxActive 4, blocking): no object lent twice, never over 4, active back to 0, counters exact. */
class Pool1ProbeTest {
    static final class Res { final int id; volatile boolean lent; Res(int id) { this.id = id; } }
    GenericObjectPool<Res> pool;
    final AtomicInteger made = new AtomicInteger();
    final AtomicInteger doubleLend = new AtomicInteger();
    final AtomicInteger maxLent = new AtomicInteger();
    final AtomicInteger lent = new AtomicInteger();
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        pool = new GenericObjectPool<>(new BasePoolableObjectFactory<Res>() {
            @Override public Res makeObject() { return new Res(made.incrementAndGet()); }
        });
        pool.setMaxActive(4);
        pool.setMaxIdle(2);
        pool.setWhenExhaustedAction(GenericObjectPool.WHEN_EXHAUSTED_BLOCK);
        pool.setMaxWait(30_000);
    }

    @AfterEach
    void check() throws Exception {
        int active = pool.getNumActive();
        int idle = pool.getNumIdle();
        pool.close();
        System.out.println("PROBE bodies=" + bodies + " made=" + made + " doubleLend=" + doubleLend + " maxLent=" + maxLent + " errors=" + errors + " active=" + active + " idle=" + idle);
        assertEquals(0, errors.get(), "borrow or return threw");
        assertEquals(0, doubleLend.get(), "an object was lent to two threads at once");
        assertTrue(maxLent.get() <= 4, "more than 4 lent: " + maxLent);
        assertEquals(0, active, "getNumActive after every object was returned");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        bodies.incrementAndGet();
        Res r = null;
        try {
            r = pool.borrowObject();
            synchronized (r) { if (r.lent) doubleLend.incrementAndGet(); r.lent = true; }
            maxLent.accumulateAndGet(lent.incrementAndGet(), Math::max);
            Thread.yield();
            lent.decrementAndGet();
            synchronized (r) { r.lent = false; }
        } catch (Throwable e) {
            errors.incrementAndGet();
            if (errors.get() < 3) System.out.println("PROBE error " + e);
        } finally {
            if (r != null) {
                try { pool.returnObject(r); } catch (Exception e) { errors.incrementAndGet(); }
            }
        }
    }
}
