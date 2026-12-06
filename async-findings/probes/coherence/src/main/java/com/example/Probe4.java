package com.example;

import com.tangosol.net.*;
import com.tangosol.util.*;
import com.tangosol.util.filter.*;
import com.tangosol.util.processor.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public class Probe4 {
    public static void main(String[] a) throws Exception {
        Probe.props();
        System.setProperty("coherence.cacheconfig", "probe-cache-config.xml");
        int threads = Integer.getInteger("threads", 8), per = Integer.getInteger("per", 500);
        String which = System.getProperty("which", "async,ensure,order,unlisten,release,invokeAll");
        if (which.contains("async")) {
            NamedCache<String,Integer> c = CacheFactory.getCache("dist-async"); c.put("k", 0);
            var fs = new ConcurrentLinkedQueue<CompletableFuture<?>>();
            Probe.run(threads, per, i -> fs.add(c.async().invoke("k", new NumberIncrementor<String,Integer,Integer>((String) null, 1, false))));
            for (var f : fs) f.get(60, TimeUnit.SECONDS);
            System.out.println("async invoke counter=" + c.get("k") + " expected " + threads * per);
        }
        if (which.contains("ensure")) {
            var seen = new ConcurrentHashMap<String, Set<Integer>>();
            Probe.run(16, 50, i -> { String n = "dist-e" + (i % 50); seen.computeIfAbsent(n, k -> ConcurrentHashMap.newKeySet()).add(System.identityHashCode(CacheFactory.getCache(n))); });
            long multi = seen.values().stream().filter(s -> s.size() > 1).count();
            System.out.println("ensureCache: names with >1 distinct instance = " + multi + " (wrappers are SafeNamedCache; identity may differ legitimately)");
        }
        if (which.contains("order")) {
            NamedCache<Integer,Integer> c = CacheFactory.getCache("dist-order");
            var last = new ConcurrentHashMap<Integer,Integer>(); var bad = new AtomicInteger(); var evs = new AtomicInteger();
            c.addMapListener(new MultiplexingMapListener<Integer,Integer>() { protected void onMapEvent(MapEvent<Integer,Integer> e) { evs.incrementAndGet(); if (e.getNewValue() != null) { Integer p = last.put(e.getKey(), e.getNewValue()); if (p != null && p > e.getNewValue()) bad.incrementAndGet(); } } });
            Probe.run(threads, per * 4, i -> { int k = i / (per * 4); c.put(k, i % (per * 4)); });
            Thread.sleep(2000);
            System.out.println("event order violations=" + bad + " events=" + evs + " expected " + threads * per * 4);
        }
        if (which.contains("unlisten")) {
            NamedCache<Integer,Integer> c = CacheFactory.getCache("dist-unl");
            var cnt = new AtomicInteger(); var afterRemove = new AtomicInteger(); var removed = new AtomicBoolean();
            var l = new MultiplexingMapListener<Integer,Integer>() { protected void onMapEvent(MapEvent<Integer,Integer> e) { cnt.incrementAndGet(); if (removed.get()) afterRemove.incrementAndGet(); } };
            c.addMapListener(l);
            var stop = new AtomicBoolean();
            var w = new Thread(() -> { int i = 0; while (!stop.get()) c.put(i++ % 100, i); }); w.start();
            Thread.sleep(500); c.removeMapListener(l); removed.set(true); Thread.sleep(2000); int mid = afterRemove.get(); Thread.sleep(500);
            stop.set(true); w.join();
            System.out.println("events after removeMapListener returned: " + afterRemove + " (in-flight tolerated; settled at " + mid + "), total " + cnt);
        }
        if (which.contains("invokeAll")) {
            NamedCache<Integer,Integer> c = CacheFactory.getCache("dist-ia");
            for (int i = 0; i < 1000; i++) c.put(i, 0);
            var rounds = new AtomicInteger();
            Probe.run(4, 50, i -> { c.invokeAll(AlwaysFilter.INSTANCE(), new NumberIncrementor<Integer,Integer,Integer>((String) null, 1, false)); rounds.incrementAndGet(); });
            var distinct = new TreeMap<Integer,Integer>(); for (int v : c.values()) distinct.merge(v, 1, Integer::sum);
            for (var e : c.entrySet()) if (e.getValue() != 200) System.out.println("odd key " + e.getKey() + " = " + e.getValue());
            System.out.println("invokeAll: distinct values after " + rounds + " rounds = " + distinct);
        }
        if (which.contains("release")) {
            var errs = new ConcurrentHashMap<String,AtomicInteger>(); var stop = new AtomicBoolean();
            var ths = new ArrayList<Thread>();
            for (int t = 0; t < 6; t++) { var th = new Thread(() -> { while (!stop.get()) { try { NamedCache<Integer,Integer> c = CacheFactory.getCache("dist-rel"); c.put(1, 1); c.get(1); } catch (Throwable e) { errs.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\\R")[0], k -> new AtomicInteger()).incrementAndGet(); } } }); th.start(); ths.add(th); }
            for (int i = 0; i < 100; i++) { Thread.sleep(20); try { CacheFactory.getCache("dist-rel").destroy(); } catch (Throwable e) { errs.computeIfAbsent("destroyer " + e, k -> new AtomicInteger()).incrementAndGet(); } }
            stop.set(true); for (var th : ths) th.join(30000);
            boolean hung = ths.stream().anyMatch(Thread::isAlive);
            System.out.println("destroy/getCache race errors = " + errs + " hung=" + hung);
        }
        CacheFactory.shutdown(); System.exit(0);
    }
}
