package com.example;

import com.tangosol.net.*;
import com.tangosol.net.cache.*;
import com.tangosol.util.*;
import com.tangosol.util.filter.*;
import com.tangosol.util.extractor.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public class Probe2 {
    public static void main(String[] a) throws Exception {
        Probe.props();
        System.setProperty("coherence.cacheconfig", "probe-cache-config.xml");
        int threads = Integer.getInteger("threads", 8), per = Integer.getInteger("per", 500);
        String which = System.getProperty("which", "near,cqc,wb,exp,evt");

        if (which.contains("near")) {
            NamedCache<Integer, Integer> near = CacheFactory.getCache("near-p");
            NamedCache<Integer, Integer> back = ((NearCache<Integer, Integer>) near).getBackCache() instanceof NamedCache ? (NamedCache<Integer, Integer>) ((NearCache<Integer, Integer>) near).getBackCache() : null;
            if (back == null) back = CacheFactory.getCache("dist-p");
            // writers go through the back cache (as another member would), readers warm the near cache
            int keys = 200; var stale = new AtomicInteger();
            for (int round = 0; round < 20; round++) {
                final int rr = round;
                for (int k = 0; k < keys; k++) near.get(k);
                NamedCache<Integer, Integer> b = back;
                Probe.run(threads, keys / threads + 1, i -> { int k = i % keys; b.put(k, rr * 1000 + k); near.get(k); });
                Thread.sleep(300);
                for (int k = 0; k < keys; k++) { Integer v = near.get(k), w = b.get(k); if (!Objects.equals(v, w)) stale.incrementAndGet(); }
            }
            System.out.println("near-cache stale entries after settle = " + stale);
        }
        if (which.contains("cqc")) {
            NamedCache<Integer, Integer> c = CacheFactory.getCache("dist-cqc");
            var cqc = new ContinuousQueryCache<Integer, Integer, Integer>(c, new GreaterFilter<>(IdentityExtractor.INSTANCE(), 50));
            var rnd = new ThreadLocal<Random>() { protected Random initialValue() { return new Random(); } };
            Probe.run(threads, per * 4, i -> { int k = rnd.get().nextInt(100); int op = rnd.get().nextInt(3); if (op == 0) c.put(k, rnd.get().nextInt(100)); else if (op == 1) c.remove(k); else c.invoke(k, new com.tangosol.util.processor.NumberIncrementor<Integer,Integer,Integer>((String) null, 1, false)); });
            Thread.sleep(1000);
            var expect = new TreeMap<Integer,Integer>(); for (var e : c.entrySet()) if (e.getValue() > 50) expect.put(e.getKey(), e.getValue());
            var got = new TreeMap<Integer,Integer>(); for (var e : cqc.entrySet()) got.put(e.getKey(), e.getValue());
            System.out.println("cqc equal to filtered cache = " + expect.equals(got) + " (" + expect.size() + " vs " + got.size() + ")");
        }
        if (which.contains("wb")) {
            NamedCache<Integer, Integer> c = CacheFactory.getCache("wb-p");
            int keys = 100;
            // each key owned by one thread: the final op per key is known
            var last = new ConcurrentHashMap<Integer,Integer>();
            Probe.run(threads, per * 4, i -> { int t = i / (per * 4); int k = (new Random(i).nextInt(keys / threads)) * threads + t; if (new Random(i * 31L).nextInt(3) == 0) { c.remove(k); last.remove(k); } else { c.put(k, i); last.put(k, i); } });
            Thread.sleep(4000);
            int bad = 0; for (int k = 0; k < keys; k++) { if (!Objects.equals(Store.DATA.get(k), last.get(k))) bad++; if (!Objects.equals(c.get(k), last.get(k))) bad += 1000; }
            System.out.println("write-behind store mismatches (cache mismatches x1000) = " + bad);
        }
        if (which.contains("exp")) {
            NamedCache<Integer, Integer> c = CacheFactory.getCache("exp-p");
            var wrong = new AtomicInteger();
            Probe.run(threads, per, i -> { c.put(i, i); Integer v = c.get(i); if (v != null && v != i) wrong.incrementAndGet(); });
            Thread.sleep(2500);
            System.out.println("expiry: wrong values " + wrong + ", size after expiry = " + c.size());
        }
        if (which.contains("evt")) {
            NamedCache<Integer, Integer> c = CacheFactory.getCache("dist-evt");
            var ins = new AtomicInteger(); var upd = new AtomicInteger(); var del = new AtomicInteger();
            c.addMapListener(new MultiplexingMapListener<Integer,Integer>() { protected void onMapEvent(MapEvent<Integer,Integer> e) { switch (e.getId()) { case MapEvent.ENTRY_INSERTED -> ins.incrementAndGet(); case MapEvent.ENTRY_UPDATED -> upd.incrementAndGet(); default -> del.incrementAndGet(); } } }, new MapEventFilter<>(MapEventFilter.E_ALL, AlwaysFilter.INSTANCE()), false);
            var iA = new AtomicInteger(); var uA = new AtomicInteger(); var dA = new AtomicInteger();
            Probe.run(threads, per * 4, i -> { int k = new Random(i).nextInt(50);
                switch (new Random(i * 7L).nextInt(3)) { case 0 -> { if (c.put(k, i) == null) iA.incrementAndGet(); else uA.incrementAndGet(); } case 1 -> { if (c.remove(k) != null) dA.incrementAndGet(); } default -> { Integer p = c.putIfAbsent(k, i); if (p == null) iA.incrementAndGet(); } } });
            Thread.sleep(2000);
            System.out.println("events ins/upd/del = " + ins + "/" + upd + "/" + del + " expected " + iA + "/" + uA + "/" + dA);
        }
        CacheFactory.shutdown();
        System.exit(0);
    }
}
