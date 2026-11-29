package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.hazelcast.config.Config;
import com.hazelcast.core.Hazelcast;
import com.hazelcast.core.HazelcastInstance;
import com.hazelcast.crdt.pncounter.PNCounter;
import com.hazelcast.flakeidgen.FlakeIdGenerator;
import com.hazelcast.map.IMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants on one embedded Hazelcast member: IMap putIfAbsent has one winner per key; IMap.merge counters
 * lose nothing; the PNCounter (single member) counts every increment; FlakeIdGenerator ids are unique.
 */
class HazelcastEmbeddedProbeTest {
    private HazelcastInstance hz;
    private IMap<Integer, Integer> map;
    private IMap<Integer, Integer> counters;
    private PNCounter atomic;
    private FlakeIdGenerator ids;
    private final AtomicInteger winners = new AtomicInteger();
    private final AtomicInteger merges = new AtomicInteger();
    private final AtomicInteger incs = new AtomicInteger();
    private final Set<Long> seenIds = ConcurrentHashMap.newKeySet();
    private final AtomicInteger dupIds = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        Config cfg = new Config();
        cfg.setClusterName("probe" + System.nanoTime());
        cfg.setProperty("hazelcast.phone.home.enabled", "false");
        cfg.setProperty("hazelcast.logging.type", "none");
        cfg.getNetworkConfig().getJoin().getMulticastConfig().setEnabled(false);
        cfg.getNetworkConfig().getJoin().getTcpIpConfig().setEnabled(false);
        cfg.getNetworkConfig().getJoin().getAutoDetectionConfig().setEnabled(false);
        hz = Hazelcast.newHazelcastInstance(cfg);
        map = hz.getMap("m");
        counters = hz.getMap("c");
        atomic = hz.getPNCounter("a");
        ids = hz.getFlakeIdGenerator("f");
    }

    @AfterEach
    void tearDown() {
        int size = map.size();
        int sum = counters.values().stream().mapToInt(Integer::intValue).sum();
        long a = atomic.get();
        hz.shutdown();
        assertEquals(0, errors.get(), "calls that threw");
        assertEquals(winners.get(), size, "putIfAbsent winners vs size");
        assertEquals(merges.get(), sum, "merge increments");
        assertEquals(incs.get(), a, "PNCounter increments");
        assertEquals(0, dupIds.get(), "duplicate flake ids");
    }

    @AsyncTest(threads = 6, invocations = 200, detectAll = true, timeoutMs = 300_000)
    void operate() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        try {
            int k = r.nextInt(64);
            if (map.putIfAbsent(k, k) == null) winners.incrementAndGet();
            counters.merge(r.nextInt(4), 1, Integer::sum);
            merges.incrementAndGet();
            atomic.incrementAndGet();
            incs.incrementAndGet();
            if (!seenIds.add(ids.newId())) dupIds.incrementAndGet();
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            e.printStackTrace();
        }
    }
}
