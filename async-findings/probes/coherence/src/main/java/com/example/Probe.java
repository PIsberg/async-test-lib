package com.example;

import com.tangosol.net.*;
import com.tangosol.util.*;
import com.tangosol.util.aggregator.*;
import com.tangosol.util.processor.*;
import com.tangosol.util.filter.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Plain-Java scenarios against an in-process, loopback-only Coherence member. */
public class Probe {
    public static class Inc extends AbstractProcessor<String,Integer,Integer> implements java.io.Serializable { public Integer process(InvocableMap.Entry<String,Integer> e){ int v=e.isPresent()?e.getValue():0; e.setValue(v+1); return v+1; } }
    public static void props() {
        System.setProperty("coherence.wka", "127.0.0.1");
        System.setProperty("coherence.localhost", "127.0.0.1");
        System.setProperty("coherence.ttl", "0"); System.setProperty("coherence.distributed.localstorage", "true");
        System.setProperty("coherence.role", "probe");
        System.setProperty("coherence.log.level", "1");
        System.setProperty("coherence.cluster", "probe-" + ProcessHandle.current().pid());
        System.setProperty("coherence.management", "none");
        System.setProperty("coherence.metrics.http.enabled", "false");
    }

    static void run(int threads, int per, java.util.function.IntConsumer body) throws Exception {
        var pool = Executors.newFixedThreadPool(threads); var start = new CyclicBarrier(threads); var fs = new ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) { final int id = t; fs.add(pool.submit(() -> { start.await(); for (int i = 0; i < per; i++) body.accept(id * per + i); return null; })); }
        for (var f : fs) f.get(120, TimeUnit.SECONDS);
        pool.shutdown();
    }

    public static void main(String[] a) throws Exception {
        props();
        int threads = Integer.getInteger("threads", 8), per = Integer.getInteger("per", 500);
        NamedCache<String, Integer> c = CacheFactory.getCache("dist-probe");
        c.clear();
        c.put("k", 0);
        // 1. invoke increment: exact count expected
        run(threads, per, i -> c.invoke("k", new NumberIncrementor<String,Integer,Integer>((String) null, 1, false)));
        System.out.println("invoke-incr (via NumberIncrementor) = " + c.get("k") + " expected " + threads * per);
        // 2. lock/get/put
        c.put("l", 0);
        run(threads, per, i -> { c.lock("l", -1); try { c.put("l", c.get("l") + 1); } finally { c.unlock("l"); } });
        System.out.println("lock-get-put = " + c.get("l") + " expected " + threads * per);
        // 3. replace CAS loop
        c.put("r", 0);
        run(threads, per, i -> { for (;;) { int v = c.get("r"); if (c.replace("r", v, v + 1)) return; } });
        System.out.println("replace-cas = " + c.get("r") + " expected " + threads * per);
        // 4. putIfAbsent uniqueness
        c.clear(); var winners = new AtomicInteger();
        run(threads, per, i -> { if (c.putIfAbsent("p" + (i % 50), i) == null) winners.incrementAndGet(); });
        System.out.println("putIfAbsent winners = " + winners + " size " + c.size() + " expected 50");
        // 5. listener events
        c.clear(); var ev = new AtomicInteger();
        c.addMapListener(new MultiplexingMapListener<String, Integer>() { protected void onMapEvent(MapEvent<String, Integer> e) { ev.incrementAndGet(); } });
        run(threads, per, i -> c.put("e" + i, i));
        Thread.sleep(2000);
        System.out.println("listener inserts = " + ev + " expected " + threads * per);
        // 6. aggregate during puts
        System.out.println("count = " + c.aggregate(new Count<>()) + " size " + c.size());
        CacheFactory.shutdown();
        System.exit(0);
    }
}
