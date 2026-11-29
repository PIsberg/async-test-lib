package com.example;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.pool2.BasePooledObjectFactory;
import org.apache.commons.pool2.PooledObject;
import org.apache.commons.pool2.impl.DefaultPooledObject;
import org.apache.commons.pool2.impl.GenericObjectPool;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

class AblateStatsTest {
    static final int MAX_TOTAL = 3;

    static final class Obj {}

    private final AtomicInteger live = new AtomicInteger();
    private final Set<Obj> leased = ConcurrentHashMap.newKeySet();
    private GenericObjectPool<Obj> pool;

    @BeforeEach
    void setUp() {
        live.set(0);
        leased.clear();
        GenericObjectPoolConfig<Obj> cfg = new GenericObjectPoolConfig<>();
        cfg.setMaxTotal(MAX_TOTAL);
        cfg.setMaxIdle(MAX_TOTAL);
        cfg.setBlockWhenExhausted(true);
        pool = new GenericObjectPool<>(new BasePooledObjectFactory<Obj>() {
            @Override
            public Obj create() {
                assertTrue(live.incrementAndGet() <= MAX_TOTAL, "more objects alive than maxTotal");
                return new Obj();
            }

            @Override
            public PooledObject<Obj> wrap(Obj o) {
                return new DefaultPooledObject<>(o);
            }

            @Override
            public void destroyObject(PooledObject<Obj> p) {
                live.decrementAndGet();
            }
        }, cfg);
        pool.setCollectDetailedStatistics(false);
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void borrowReturnInvalidateNeverLeasesTwice() throws Exception {
        Obj o = pool.borrowObject();
        try {
            assertTrue(leased.add(o), "pool leased one object to two borrowers");
        } finally {
            leased.remove(o);
            if (ThreadLocalRandom.current().nextInt(5) == 0) {
                pool.invalidateObject(o);
            } else {
                pool.returnObject(o);
            }
        }
    }
}
