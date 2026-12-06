package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import org.apache.ignite.*;
import org.apache.ignite.configuration.CacheConfiguration;
import org.apache.ignite.cache.CacheAtomicityMode;
import org.apache.ignite.transactions.*;
import org.junit.jupiter.api.*;

/** Interrupt each blocking public call on the calling thread: report exception thrown, flag afterwards, and whether the effect happened anyway. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InterruptTest {
    Ignite a, b;
    @BeforeAll void up() { a = Node.start("ia"); b = Node.start("ib"); }
    @AfterAll void down() { try { b.close(); } catch (Throwable t) {} try { a.close(); } catch (Throwable t) {} }

    interface Body { void run() throws Throwable; }
    static void probe(String name, Body pre, Body body) throws Exception {
        int silentLost = 0, flagKept = 0, threw = 0, threwFlagLost = 0, n = 20; Map<String,Integer> ex = new TreeMap<>();
        for (int i = 0; i < n; i++) {
            var r = new Object[3];
            var t = new Thread(() -> { try { pre.run(); } catch (Throwable e) { r[2] = e; return; }
                Thread.currentThread().interrupt(); String e = "none";
                try { body.run(); } catch (Throwable x) { e = x.getClass().getSimpleName() + (x.getCause() != null ? "<-" + x.getCause().getClass().getSimpleName() : ""); }
                r[0] = e; r[1] = Thread.currentThread().isInterrupted(); });
            t.start(); t.join(30000); if (t.isAlive()) { ex.merge("HANG", 1, Integer::sum); t.interrupt(); t.join(5000); continue; }
            if (r[2] != null) { ex.merge("PRE:" + r[2], 1, Integer::sum); continue; }
            String e = (String) r[0]; boolean flag = (Boolean) r[1];
            ex.merge(e + (flag ? "+flag" : "-flag"), 1, Integer::sum);
        }
        System.out.println("RESULT interrupt " + name + " " + ex);
    }

    @Test void calls() throws Exception {
        IgniteCache<Integer,Integer> c = a.getOrCreateCache(new CacheConfiguration<Integer,Integer>("ic").setBackups(1));
        IgniteCache<Integer,Integer> tc = a.getOrCreateCache(new CacheConfiguration<Integer,Integer>("itc").setBackups(1).setAtomicityMode(CacheAtomicityMode.TRANSACTIONAL));
        Body no = () -> {};
        probe("atomic.put", no, () -> c.put(1, 1));
        probe("atomic.get", no, () -> c.get(1));
        probe("atomic.putAll", no, () -> c.putAll(Map.of(1, 1, 2, 2)));
        probe("atomic.invoke", no, () -> c.invoke(1, (e, x) -> { e.setValue(5); return null; }));
        probe("atomic.query", no, () -> c.query(new org.apache.ignite.cache.query.ScanQuery<Integer,Integer>()).getAll());
        probe("atomic.putAsync.get", no, () -> c.putAsync(1, 1).get());
        probe("tx.put", no, () -> tc.put(1, 1));
        probe("tx.commit", no, () -> { try (Transaction tx = a.transactions().txStart(TransactionConcurrency.PESSIMISTIC, TransactionIsolation.REPEATABLE_READ)) { tc.put(1, 2); tx.commit(); } });
        probe("tx.commit.opt", no, () -> { try (Transaction tx = a.transactions().txStart(TransactionConcurrency.OPTIMISTIC, TransactionIsolation.SERIALIZABLE)) { tc.put(1, 2); tx.commit(); } });
        probe("atomicLong.inc", no, () -> a.atomicLong("iAl", 0, true).incrementAndGet());
        probe("sequence.inc", no, () -> a.atomicSequence("iSq", 0, true).incrementAndGet());
        IgniteSemaphore s = a.semaphore("iSem", 1, false, true);
        probe("sem.acquire.free", no, () -> { s.acquire(); s.release(); });
        probe("sem.tryAcquire", no, () -> { if (s.tryAcquire()) s.release(); });
        IgniteLock l = a.reentrantLock("iLk", true, false, true);
        probe("lock.lock", no, () -> { l.lock(); l.unlock(); });
        probe("lock.lockInterruptibly", no, () -> { l.lockInterruptibly(); l.unlock(); });
        IgniteCountDownLatch lt = a.countDownLatch("iLt", 0, false, true);
        probe("latch.await.zero", no, () -> lt.await());
        probe("compute.call", no, () -> a.compute().call(() -> 1));
        probe("compute.broadcast", no, () -> a.compute().broadcast(() -> 1));
        IgniteQueue<Integer> q = a.queue("iQ", 0, new org.apache.ignite.configuration.CollectionConfiguration().setBackups(1));
        probe("queue.put/poll", no, () -> { q.put(1); q.poll(); });
        probe("createCache", no, () -> { a.getOrCreateCache("icc" + System.nanoTime()); });
        probe("destroyCache", () -> a.getOrCreateCache("idc"), () -> a.destroyCache("idc"));
        probe("cluster.nodes", no, () -> a.cluster().nodes());
        probe("streamer.addData", no, () -> { try (var st = a.dataStreamer("ic")) { st.addData(1, 1); st.flush(); } });
    }
}
