package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.curator.framework.CuratorFramework;
import org.apache.curator.framework.CuratorFrameworkFactory;
import org.apache.curator.framework.recipes.atomic.DistributedAtomicLong;
import org.apache.curator.framework.recipes.locks.InterProcessMutex;
import org.apache.curator.retry.RetryNTimes;
import org.apache.curator.test.TestingServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants against an in-process ZooKeeper (curator-test TestingServer): one InterProcessMutex shared by all
 * threads (Curator documents it as usable from many threads in one process) admits one holder at a time and every
 * acquire is released; a counter incremented under the mutex loses nothing; DistributedAtomicLong counts every
 * successful increment.
 */
class CuratorMutexProbeTest {
    private TestingServer zk;
    private CuratorFramework client;
    private InterProcessMutex mutex;
    private DistributedAtomicLong atomic;
    private final AtomicInteger inside = new AtomicInteger();
    private final AtomicInteger maxInside = new AtomicInteger();
    private int guarded;
    private final AtomicInteger acquired = new AtomicInteger();
    private final AtomicInteger atomicOk = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        zk = new TestingServer(true);
        client = CuratorFrameworkFactory.newClient(zk.getConnectString(), new RetryNTimes(3, 100));
        client.start();
        client.blockUntilConnected(30, TimeUnit.SECONDS);
        mutex = new InterProcessMutex(client, "/probe/lock");
        atomic = new DistributedAtomicLong(client, "/probe/counter", new RetryNTimes(50, 10));
    }

    @AfterEach
    void tearDown() throws Exception {
        long counter = atomic.get().postValue();
        boolean held = mutex.isAcquiredInThisProcess();
        client.close();
        zk.close();
        assertEquals(0, errors.get(), "calls that threw");
        assertEquals(1, maxInside.get(), "holders inside the mutex at once");
        assertEquals(acquired.get(), guarded, "increments made under the mutex");
        assertEquals(false, held, "mutex still held at the end");
        assertEquals(atomicOk.get(), counter, "DistributedAtomicLong successful increments");
    }

    @AsyncTest(threads = 4, invocations = 50, detectAll = true, timeoutMs = 600_000)
    void lockAndCount() {
        try {
            if (mutex.acquire(30, TimeUnit.SECONDS)) {
                try {
                    maxInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
                    guarded++;
                    acquired.incrementAndGet();
                    inside.decrementAndGet();
                } finally {
                    mutex.release();
                }
            }
            if (atomic.increment().succeeded()) atomicOk.incrementAndGet();
        } catch (Exception e) {
            errors.incrementAndGet();
            e.printStackTrace();
        }
    }
}
