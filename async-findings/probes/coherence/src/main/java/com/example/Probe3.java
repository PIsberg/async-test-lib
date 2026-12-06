package com.example;

import com.tangosol.net.cache.*;
import com.tangosol.util.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

/** Coherence's own in-process map classes, no cluster: plain-Java repros. */
public class Probe3 {
    static int T = Integer.getInteger("threads", 8), N = Integer.getInteger("per", 20000);

    static void mapChecks(String name, Supplier<Map<Integer,Integer>> mk) throws Exception {
        // computeIfAbsent: function must run once per key
        var m = mk.get(); var calls = new AtomicInteger();
        Probe.run(T, N, i -> m.computeIfAbsent(i % 100, k -> { calls.incrementAndGet(); return k; }));
        System.out.println(name + " computeIfAbsent calls=" + calls + " size=" + m.size() + " (expected 100/100)");
        // merge counter
        var m2 = mk.get();
        Probe.run(T, N, i -> m2.merge(i % 10, 1, Integer::sum));
        int sum = 0; for (int v : m2.values()) sum += v;
        System.out.println(name + " merge sum=" + sum + " expected " + T * N);
        // compute counter
        var m3 = mk.get();
        Probe.run(T, N, i -> m3.compute(i % 10, (k, v) -> v == null ? 1 : v + 1));
        sum = 0; for (int v : m3.values()) sum += v;
        System.out.println(name + " compute sum=" + sum + " expected " + T * N);
        // put/remove then size vs iteration
        var m4 = mk.get();
        Probe.run(T, N, i -> { int k = new Random(i).nextInt(500); if (i % 3 == 0) m4.remove(k); else m4.put(k, i); });
        int cnt = 0; for (var e : m4.entrySet()) cnt++;
        System.out.println(name + " size()=" + m4.size() + " iterated=" + cnt + " keySet=" + m4.keySet().size());
        // putIfAbsent winners
        var m5 = mk.get(); var win = new AtomicInteger();
        Probe.run(T, N, i -> { if (m5.putIfAbsent(i % 100, i) == null) win.incrementAndGet(); });
        System.out.println(name + " putIfAbsent winners=" + win + " expected 100");
        // replace(k,old,new) / remove(k,v) CAS
        var m6 = mk.get(); m6.put(0, 0);
        Probe.run(T, N, i -> { for (;;) { int v = m6.get(0); if (m6.replace(0, v, v + 1)) return; } });
        System.out.println(name + " replace-cas=" + m6.get(0) + " expected " + T * N);
    }

    public static void main(String[] a) throws Exception {
        mapChecks("SafeHashMap", SafeHashMap::new);
        mapChecks("SegmentedHashMap", SegmentedHashMap::new);
        mapChecks("ObservableHashMap", ObservableHashMap::new);
        mapChecks("LocalCache", () -> new LocalCache(1_000_000));
        mapChecks("ConcurrentHashMap(control)", ConcurrentHashMap::new);
        // eviction bound
        var lc = new LocalCache(1000);
        Probe.run(T, N, i -> lc.put(i, i));
        System.out.println("LocalCache bound 1000: size=" + lc.size() + " units=" + lc.getUnits());
        // eviction listener accounting
        var lc2 = new LocalCache(1000); var ins = new AtomicInteger(); var del = new AtomicInteger();
        lc2.addMapListener(new MultiplexingMapListener() { protected void onMapEvent(MapEvent e) { if (e.getId() == MapEvent.ENTRY_INSERTED) ins.incrementAndGet(); else if (e.getId() == MapEvent.ENTRY_DELETED) del.incrementAndGet(); } });
        Probe.run(T, N, i -> lc2.put(i % 5000, i));
        Thread.sleep(500);
        System.out.println("LocalCache events: ins-del=" + (ins.get() - del.get()) + " size=" + lc2.size());
        System.exit(0);
    }
}
