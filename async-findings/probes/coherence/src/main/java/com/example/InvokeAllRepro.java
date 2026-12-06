package com.example;

import com.tangosol.net.*;
import com.tangosol.util.filter.*;
import com.tangosol.util.processor.*;
import java.util.*;

/**
 * Agent-free repro: T threads each call invokeAll(AlwaysFilter, NumberIncrementor) R/T times on a cache of K keys.
 * Every key must end at R. With a worker pool (-Dprobe.threads=4) one key ends short.
 * -Dcfg=default uses the shipped coherence-cache-config.xml (dynamic worker pool) instead of probe-cache-config.xml.
 * Run: java -Dprobe.threads=4 -Dthreads=4 -cp ... com.example.InvokeAllRepro
 */
public class InvokeAllRepro {
    public static void main(String[] a) throws Exception {
        Probe.props(); if (!"default".equals(System.getProperty("cfg"))) System.setProperty("coherence.cacheconfig", "probe-cache-config.xml");
        NamedCache<Integer, Integer> c = CacheFactory.getCache("dist-ia5");
        int keys = Integer.getInteger("keys", 1000), rounds = Integer.getInteger("rounds", 200), thr = Integer.getInteger("threads", 4);
        for (int i = 0; i < keys; i++) c.put(i, 0);
        Probe.run(thr, rounds / thr, i -> c.invokeAll(AlwaysFilter.INSTANCE(), new NumberIncrementor<Integer, Integer, Integer>((String) null, 1, false)));
        var h = new TreeMap<Integer, Integer>(); var strategy = ((PartitionedService) c.getCacheService()).getKeyPartitioningStrategy();
        for (int k = 0; k < keys; k++) {
            int v = c.get(k); h.merge(v, 1, Integer::sum);
            if (v != rounds) { var mates = new ArrayList<Integer>(); for (int j = 0; j < keys; j++) if (strategy.getKeyPartition(j) == strategy.getKeyPartition(k)) mates.add(j);
                System.out.println("short key " + k + " = " + v + " (expected " + rounds + ") partition " + strategy.getKeyPartition(k) + " keys in it " + mates); }
        }
        System.out.println("RESULT histogram(value=keys) " + h);
        CacheFactory.shutdown(); System.exit(h.size() == 1 ? 0 : 1);
    }
}
