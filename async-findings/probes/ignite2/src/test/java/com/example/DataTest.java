package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.cache.processor.MutableEntry;
import org.apache.ignite.*;
import org.apache.ignite.cache.CacheAtomicityMode;
import org.apache.ignite.configuration.CacheConfiguration;
import org.apache.ignite.transactions.*;
import org.junit.jupiter.api.*;

/** Plain-thread (agent-free repro) scenarios on a two-node in-JVM cluster, persistence off. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DataTest {
    Ignite a, b;
    static final int T = Integer.getInteger("threads", 8), N = Integer.getInteger("per", 500);

    @BeforeAll void up() { a = Node.start("a"); b = Node.start("b"); }
    @AfterAll void down() { b.close(); a.close(); }

    static void par(int threads, java.util.function.IntConsumer body) throws Exception {
        var ex = Executors.newFixedThreadPool(threads); var bar = new CyclicBarrier(threads); var fs = new ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) { int id = t; fs.add(ex.submit(() -> { try { bar.await(); } catch (Exception e) { throw new RuntimeException(e); } body.accept(id); })); }
        for (var f : fs) f.get(120, TimeUnit.SECONDS);
        ex.shutdown();
    }

    @Test void atomicCounterInvoke() throws Exception {
        for (var m : new CacheAtomicityMode[]{CacheAtomicityMode.ATOMIC, CacheAtomicityMode.TRANSACTIONAL}) {
            IgniteCache<String,Integer> c = a.getOrCreateCache(new CacheConfiguration<String,Integer>("inv" + m).setAtomicityMode(m).setBackups(1));
            c.put("k", 0);
            par(T, id -> { IgniteCache<String,Integer> cc = (id % 2 == 0 ? a : b).cache("inv" + m); for (int i = 0; i < N; i++) cc.invoke("k", (MutableEntry<String,Integer> e, Object... x) -> { e.setValue(e.getValue() + 1); return null; }); });
            System.out.println("RESULT invoke " + m + " expected=" + T * N + " got=" + c.get("k"));
        }
    }

    @Test void replaceCas() throws Exception {
        IgniteCache<String,Integer> c = a.getOrCreateCache(new CacheConfiguration<String,Integer>("cas").setBackups(1));
        c.put("k", 0); var ok = new AtomicInteger();
        par(T, id -> { IgniteCache<String,Integer> cc = (id % 2 == 0 ? a : b).cache("cas"); for (int i = 0; i < N; i++) { for (;;) { int v = cc.get("k"); if (cc.replace("k", v, v + 1)) { ok.incrementAndGet(); break; } } } });
        System.out.println("RESULT replaceCas expected=" + T * N + " got=" + c.get("k") + " ok=" + ok);
    }

    @Test void putIfAbsent() throws Exception {
        IgniteCache<Integer,Integer> c = a.getOrCreateCache(new CacheConfiguration<Integer,Integer>("pia").setBackups(1));
        var winners = new AtomicInteger();
        par(T, id -> { IgniteCache<Integer,Integer> cc = (id % 2 == 0 ? a : b).cache("pia"); for (int i = 0; i < N; i++) if (cc.putIfAbsent(i, id)) winners.incrementAndGet(); });
        System.out.println("RESULT putIfAbsent keys=" + N + " winners=" + winners + " size=" + c.size());
    }

    @Test void txCounters() throws Exception {
        for (var conc : TransactionConcurrency.values()) for (var iso : new TransactionIsolation[]{TransactionIsolation.REPEATABLE_READ, TransactionIsolation.SERIALIZABLE}) {
            if (conc == TransactionConcurrency.PESSIMISTIC && iso == TransactionIsolation.SERIALIZABLE) continue;
            String n = "tx" + conc + iso;
            IgniteCache<String,Integer> c = a.getOrCreateCache(new CacheConfiguration<String,Integer>(n).setAtomicityMode(CacheAtomicityMode.TRANSACTIONAL).setBackups(1));
            c.put("x", 0); c.put("y", 0); var commits = new AtomicInteger(); var rb = new AtomicInteger();
            int per = N / 5;
            par(T, id -> { Ignite g = id % 2 == 0 ? a : b; IgniteCache<String,Integer> cc = g.cache(n);
                for (int i = 0; i < per; i++) { for (;;) { try (Transaction tx = g.transactions().txStart(conc, iso)) { int x = cc.get("x"); int y = cc.get("y"); cc.put("x", x + 1); cc.put("y", y + 1); tx.commit(); commits.incrementAndGet(); break; } catch (TransactionOptimisticException | TransactionRollbackException e) { rb.incrementAndGet(); } } } });
            System.out.println("RESULT tx " + conc + " " + iso + " commits=" + commits + " rollbacks=" + rb + " x=" + c.get("x") + " y=" + c.get("y"));
        }
    }

    @Test void atomics() throws Exception {
        IgniteAtomicLong al = a.atomicLong("al", 0, true); IgniteAtomicSequence sq = a.atomicSequence("sq", 0, true);
        var ids = ConcurrentHashMap.<Long>newKeySet(); var dup = new AtomicInteger();
        par(T, id -> { Ignite g = id % 2 == 0 ? a : b; var l = g.atomicLong("al", 0, false); var s = g.atomicSequence("sq", 0, false);
            for (int i = 0; i < N; i++) { l.incrementAndGet(); if (!ids.add(s.incrementAndGet())) dup.incrementAndGet(); } });
        System.out.println("RESULT atomicLong expected=" + T * N + " got=" + al.get() + " seqDup=" + dup + " seqIds=" + ids.size());
        IgniteAtomicReference<Integer> ref = a.atomicReference("ref", 0, true); var okc = new AtomicInteger();
        par(T, id -> { var r = (id % 2 == 0 ? a : b).<Integer>atomicReference("ref", 0, false); for (int i = 0; i < N / 5; i++) for (;;) { int v = r.get(); if (r.compareAndSet(v, v + 1)) { okc.incrementAndGet(); break; } } });
        System.out.println("RESULT atomicRef expected=" + T * (N / 5) + " got=" + ref.get() + " ok=" + okc);
    }

    @Test void semaphoreAndLock() throws Exception {
        IgniteSemaphore sem = a.semaphore("sem", 3, true, true); var inside = new AtomicInteger(); var max = new AtomicInteger();
        par(T, id -> { var s = (id % 2 == 0 ? a : b).semaphore("sem", 3, true, false); for (int i = 0; i < N / 5; i++) { s.acquire(); int c = inside.incrementAndGet(); max.accumulateAndGet(c, Math::max); Thread.onSpinWait(); inside.decrementAndGet(); s.release(); } });
        System.out.println("RESULT semaphore maxInside=" + max + " (limit 3) available=" + sem.availablePermits());
        IgniteLock lk = a.reentrantLock("lk", true, false, true); int[] plain = {0};
        par(T, id -> { var l = (id % 2 == 0 ? a : b).reentrantLock("lk", true, false, false); for (int i = 0; i < N / 5; i++) { l.lock(); try { plain[0]++; } finally { l.unlock(); } } });
        System.out.println("RESULT lock expected=" + T * (N / 5) + " got=" + plain[0]);
        IgniteCountDownLatch cdl = a.countDownLatch("cdl", T, false, true);
        par(T, id -> (id % 2 == 0 ? a : b).countDownLatch("cdl", T, false, false).countDown());
        System.out.println("RESULT latch count=" + cdl.count());
    }
}
