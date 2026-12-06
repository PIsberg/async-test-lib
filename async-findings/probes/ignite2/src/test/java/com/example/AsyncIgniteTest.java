package com.example;

import java.util.concurrent.atomic.*;
import org.apache.ignite.*;
import org.apache.ignite.cache.CacheAtomicityMode;
import org.apache.ignite.configuration.CacheConfiguration;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;

/** Library check: 8 workers on a 2-node cluster mixing atomics, a lock-protected plain counter and an interrupted put of a new Externalizable. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AsyncIgniteTest {
    Ignite a, b; IgniteCache<Integer,Object> c; IgniteAtomicLong al; IgniteLock lk; int plain; final AtomicInteger seq = new AtomicInteger();
    @BeforeAll void up() { a = Node.start("xa"); b = Node.start("xb"); c = a.getOrCreateCache(new CacheConfiguration<Integer,Object>("x").setAtomicityMode(CacheAtomicityMode.ATOMIC).setBackups(1)); al = a.atomicLong("xal", 0, true); lk = a.reentrantLock("xlk", true, false, true); }
    @AfterAll void down() { System.out.println("RESULT async plain=" + plain + " atomic=" + al.get() + " handlerCalls=" + Node.FAILURES.size()); try { b.close(); } catch (Throwable t) {} try { a.close(); } catch (Throwable t) {} }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
    void mixed() {
        int id = seq.getAndIncrement();
        c.put(id % 50, id); c.get(id % 50); al.incrementAndGet();
        lk.lock(); try { plain++; } finally { lk.unlock(); }
        if (id == 0) { Thread.currentThread().interrupt(); try { c.put(1000, new ExternalizableTest.Ext(1)); } catch (RuntimeException e) { } Thread.interrupted(); }
    }
}
