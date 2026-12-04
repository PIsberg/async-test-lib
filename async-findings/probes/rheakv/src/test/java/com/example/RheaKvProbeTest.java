package com.example;

import static com.example.Cluster.bytes;
import static com.example.Cluster.string;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.alipay.sofa.jraft.rhea.client.RheaKVStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import se.deversity.asynctest.AsyncTest;

/** Eight threads sharing one client of a three-node, one-region RheaKV cluster (RocksDB unless -Dstorage=Memory). */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RheaKvProbeTest {
    static Cluster cluster;
    static RheaKVStore kv;
    static final AtomicInteger merges = new AtomicInteger();
    static final AtomicInteger tickets = new AtomicInteger();
    static final ConcurrentHashMap<Integer, AtomicInteger> accepted = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() throws Exception {
        cluster = Cluster.start();
        kv = cluster.store();
        kv.bPut("merged", bytes("first"));
        for (int k = 0; k < 400; k++) kv.bPut("claim" + k, bytes("free"));
    }

    @AfterAll
    static void stop() {
        cluster.close();
    }

    /** Control: an unconditional append, which the state machine also applies in batches. */
    @Order(1)
    @AsyncTest(threads = 8, invocations = 50, timeoutMs = 300_000)
    void append() {
        kv.bMerge("merged", "x");
        merges.incrementAndGet();
    }

    @Order(2)
    @Test
    void everyAppendIsThere() {
        assertEquals(merges.get() + 1, string(kv.bGet("merged")).split(",").length);
    }

    /** Eight executions at a time try to move the same key from "free" to their own name. */
    @Order(3)
    @AsyncTest(threads = 8, invocations = 50, timeoutMs = 300_000)
    void claim() {
        int ticket = tickets.getAndIncrement();
        int key = ticket / 8;
        if (kv.bCompareAndPut("claim" + key, bytes("free"), bytes("ticket" + ticket))) {
            accepted.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
        }
    }

    @Order(4)
    @Test
    void oneWinnerPerKeyAndTheSameOnEveryNode() throws Exception {
        long several = accepted.values().stream().filter(n -> n.get() > 1).count();
        Thread.sleep(3_000);
        List<String> differ = new ArrayList<>();
        for (int k : accepted.keySet()) {
            String a = cluster.local(0, "claim" + k), b = cluster.local(1, "claim" + k), c = cluster.local(2, "claim" + k);
            if (!(Objects.equals(a, b) && Objects.equals(b, c))) differ.add("claim" + k);
        }
        System.out.println("claimed keys=" + accepted.size() + " severalWinners=" + several + " nodesDiffer=" + differ.size());
        assertEquals(0, several + differ.size(), "keys with several winners=" + several + ", keys whose nodes differ=" + differ.size());
    }
}
