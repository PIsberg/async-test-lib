package com.example;

import com.github.fppt.jedismock.RedisServer;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import redis.clients.jedis.*;
import se.deversity.asynctest.AsyncTest;

/** Eight workers borrow from one JedisPool: INCR, own key set/get, pipeline, MULTI/EXEC. */
class PoolTest {
    static RedisServer server; static JedisPool pool;
    static final AtomicInteger seq = new AtomicInteger(), wrong = new AtomicInteger(), calls = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception { server = RedisServer.newRedisServer().start(); pool = new JedisPool(server.getHost(), server.getBindPort()); }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
    void borrow() {
        int n = seq.getAndIncrement(); String k = "k" + n;
        try (Jedis j = pool.getResource()) {
            j.incr("ctr"); calls.incrementAndGet();
            j.set(k, "v" + n); if (!("v" + n).equals(j.get(k))) wrong.incrementAndGet();
            Pipeline p = j.pipelined(); var r = p.get(k); p.incr("pc"); p.sync(); if (!("v" + n).equals(r.get())) wrong.incrementAndGet();
            Transaction t = j.multi(); t.incr("tx"); t.exec();
        }
    }

    @AfterAll
    static void report() throws Exception {
        try (Jedis j = pool.getResource()) { System.out.println("RESULT ctr=" + j.get("ctr") + " calls=" + calls + " pc=" + j.get("pc") + " tx=" + j.get("tx") + " wrong=" + wrong + " active=" + (pool.getNumActive() - 1)); }
        pool.close(); server.stop();
    }
}
