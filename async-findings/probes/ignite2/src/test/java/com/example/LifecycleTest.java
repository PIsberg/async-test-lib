package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.cache.Cache;
import javax.cache.CacheException;
import javax.cache.event.*;
import org.apache.ignite.*;
import org.apache.ignite.cache.query.*;
import org.apache.ignite.configuration.CacheConfiguration;
import org.apache.ignite.lang.*;
import org.junit.jupiter.api.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LifecycleTest {
    Ignite a, b;
    @BeforeAll void up() { a = Node.start("la"); b = Node.start("lb"); }
    @AfterAll void down() { try { b.close(); } catch (Throwable t) {} try { a.close(); } catch (Throwable t) {} }

    @Test void continuousQuery() throws Exception {
        IgniteCache<Integer,Integer> c = a.getOrCreateCache(new CacheConfiguration<Integer,Integer>("cq").setBackups(1));
        for (int k = 0; k < 100; k++) c.put(k, 0);
        var created = new AtomicInteger(); var updated = new AtomicInteger(); var seq = new ConcurrentHashMap<Integer,Integer>(); var disorder = new AtomicInteger(); var dupInit = new AtomicInteger();
        ContinuousQuery<Integer,Integer> q = new ContinuousQuery<>();
        q.setInitialQuery(new ScanQuery<>());
        q.setLocalListener(evts -> { for (CacheEntryEvent<? extends Integer,? extends Integer> e : evts) { if (e.getEventType() == EventType.UPDATED) updated.incrementAndGet(); else created.incrementAndGet();
            Integer prev = seq.put(e.getKey(), e.getValue()); if (prev != null && e.getValue() <= prev) disorder.incrementAndGet(); } });
        int writers = 4, per = 2000; var done = new CountDownLatch(writers);
        try (QueryCursor<Cache.Entry<Integer,Integer>> cur = c.query(q)) {
            int init = 0; for (var e : cur) init++;
            for (int w = 0; w < writers; w++) { int id = w; new Thread(() -> { var cc = (id % 2 == 0 ? a : b).<Integer,Integer>cache("cq"); for (int i = 1; i <= per; i++) cc.put(id * 25 + (i % 25), i + id * 1000000); done.countDown(); }).start(); }
            done.await(); Thread.sleep(2000);
            System.out.println("RESULT cq init=" + init + " created=" + created + " updated=" + updated + " expectedUpdates=" + writers * per + " disorderPerKey=" + disorder);
        }
    }

    @Test void destroyDuringUse() throws Exception {
        for (int round = 0; round < 5; round++) {
            String n = "dd" + round; a.getOrCreateCache(n);
            var stop = new AtomicBoolean(); var weird = new ConcurrentLinkedQueue<String>(); var ops = new AtomicLong();
            var ts = new ArrayList<Thread>();
            for (int t = 0; t < 6; t++) { int id = t; var th = new Thread(() -> { var g = id % 2 == 0 ? a : b; while (!stop.get()) { try { var cc = g.<Integer,Integer>cache(n); if (cc == null) { Thread.sleep(1); continue; } cc.put(id, 1); cc.get(id); cc.query(new ScanQuery<Integer,Integer>()).getAll(); ops.incrementAndGet(); }
                catch (IllegalStateException | CacheException e) { } catch (IgniteException e) { } catch (InterruptedException e) { return; } catch (Throwable e) { weird.add(e.getClass().getName() + ": " + e.getMessage()); } } }); th.start(); ts.add(th); }
            Thread.sleep(300); b.destroyCache(n); Thread.sleep(300); stop.set(true);
            long t0 = System.nanoTime(); boolean hung = false; for (var th : ts) { th.join(20000); if (th.isAlive()) { hung = true; } }
            System.out.println("RESULT destroy round=" + round + " ops=" + ops + " hung=" + hung + " weird=" + new HashSet<>(weird) + " joinMs=" + (System.nanoTime() - t0) / 1000000);
        }
    }

    @Test void nodeStopUnderLoad() throws Exception {
        Ignite g = Node.start("victim"); IgniteCache<Integer,Integer> c = g.getOrCreateCache(new CacheConfiguration<Integer,Integer>("stp").setBackups(0));
        var stop = new AtomicBoolean(); var weird = new ConcurrentLinkedQueue<String>(); var ts = new ArrayList<Thread>();
        for (int t = 0; t < 8; t++) { int id = t; var th = new Thread(() -> { while (!stop.get()) { try { c.put(id, 1); c.get(id); c.invoke(id, (e, x) -> { e.setValue(2); return null; }); g.atomicLong("sl", 0, true).incrementAndGet(); }
            catch (IllegalStateException | CacheException | IgniteException e) { } catch (Throwable e) { weird.add(e.getClass().getName()); } } }); th.start(); ts.add(th); }
        Thread.sleep(500); long t0 = System.nanoTime(); g.close(); long closeMs = (System.nanoTime() - t0) / 1000000; stop.set(true); boolean hung = false; for (var th : ts) { th.join(20000); hung |= th.isAlive(); }
        System.out.println("RESULT stop closeMs=" + closeMs + " hung=" + hung + " weird=" + new HashSet<>(weird));
    }

    @Test void computeAndData() throws Exception {
        var cnt = new AtomicInteger(); var ex = Executors.newFixedThreadPool(8); var fs = new ArrayList<Future<Integer>>();
        for (int i = 0; i < 400; i++) { int x = i; fs.add(ex.submit(() -> a.compute().call(() -> x * 2))); }
        int bad = 0; for (int i = 0; i < fs.size(); i++) if (fs.get(i).get() != i * 2) bad++;
        IgniteQueue<Integer> q = a.queue("q", 0, new org.apache.ignite.configuration.CollectionConfiguration().setBackups(1));
        var taken = ConcurrentHashMap.<Integer>newKeySet(); var dup = new AtomicInteger(); var prod = new CountDownLatch(4);
        for (int p = 0; p < 4; p++) { int id = p; new Thread(() -> { var qq = (id % 2 == 0 ? a : b).<Integer>queue("q", 0, null); for (int i = 0; i < 500; i++) qq.put(id * 1000 + i); prod.countDown(); }).start(); }
        var cons = new ArrayList<Thread>(); for (int cI = 0; cI < 4; cI++) { var th = new Thread(() -> { var qq = a.<Integer>queue("q", 0, null); Integer v; while (true) { v = qq.poll(); if (v == null) { if (prod.getCount() == 0 && qq.isEmpty()) return; continue; } if (!taken.add(v)) dup.incrementAndGet(); } }); th.start(); cons.add(th); }
        for (var th : cons) th.join(60000);
        System.out.println("RESULT compute bad=" + bad + " queue taken=" + taken.size() + " expected=2000 dup=" + dup);
        ex.shutdown();
    }
}
