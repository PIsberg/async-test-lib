package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ratis.client.RaftClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Eight threads increment and read a counter replicated over three peers, while every tenth round one
 * body stops the leader and starts it again. Acknowledged values must be distinct, none lost or
 * applied twice, and a read must not be older than a value acknowledged before it started.
 */
class ClusterProbeTest {
    static Cluster cluster;
    static final List<RaftClient> clients = new CopyOnWriteArrayList<>();
    static final ThreadLocal<RaftClient> client = ThreadLocal.withInitial(() -> {
        RaftClient c = cluster.client();
        clients.add(c);
        return c;
    });
    static final Map<Long, Boolean> acknowledged = new ConcurrentHashMap<>();
    static final AtomicInteger bodies = new AtomicInteger(), duplicates = new AtomicInteger(), olderReads = new AtomicInteger(), stops = new AtomicInteger();
    static final AtomicLong highest = new AtomicLong();

    @BeforeAll
    static void start() throws Exception {
        cluster = new Cluster(true);
    }

    @AsyncTest(threads = 8, invocations = 25, detectAll = true, timeoutMs = 400000)
    void incrementAndRead() throws Exception {
        if (bodies.getAndIncrement() % 64 == 32) {
            int leader = cluster.leader();
            if (leader >= 0) {
                cluster.servers[leader].close();
                cluster.start(leader, false);
                stops.incrementAndGet();
            }
        }
        for (int i = 0; i < 3; i++) {
            long written = Cluster.increment(client.get());
            if (acknowledged.put(written, true) != null) duplicates.incrementAndGet();
            highest.accumulateAndGet(written, Math::max);
            long floor = highest.get();
            if (Cluster.read(client.get()) < floor) olderReads.incrementAndGet();
        }
    }

    @AfterAll
    static void verify() throws Exception {
        long last = Cluster.read(client.get());
        String out = "PROBE ratis leaderStops=" + stops + " acknowledged=" + acknowledged.size() + " finalRead=" + last + " duplicateReplies=" + duplicates + " olderReads=" + olderReads;
        System.out.println(out);
        for (RaftClient c : clients) c.close();
        cluster.close();
        assertEquals(acknowledged.size(), last, out);
        assertEquals(0, duplicates.get(), out);
        assertEquals(0, olderReads.get(), out);
    }
}
