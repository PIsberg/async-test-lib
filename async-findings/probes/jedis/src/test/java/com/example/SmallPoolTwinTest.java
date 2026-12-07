package com.example;

import com.github.fppt.jedismock.RedisServer;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import redis.clients.jedis.*;
import se.deversity.asynctest.AsyncTest;

/**
 * Eight workers on a JedisPool of two, so every Jedis changes threads (#1983). With
 * fields=true;collections=true nothing is reported; with the default agent Jedis.dataSource is still
 * a PROMPT finding, since that mode weaves no call sites (#2057).
 */
class SmallPoolTwinTest {
    static RedisServer server; static JedisPool pool;
    static final AtomicInteger wrong = new AtomicInteger();
    static final java.util.Set<String> pairs = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @BeforeAll
    static void start() throws Exception {
        server = RedisServer.newRedisServer().start();
        JedisPoolConfig config = new JedisPoolConfig(); config.setMaxTotal(2); config.setMaxIdle(2);
        pool = new JedisPool(config, server.getHost(), server.getBindPort());
    }

    @AsyncTest(threads = 8, invocations = 50, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
    void borrow() {
        try (Jedis j = pool.getResource()) {
            pairs.add(System.identityHashCode(j) + "/" + Thread.currentThread().getName());
            j.incr("ctr"); if (j.get("ctr") == null) wrong.incrementAndGet();
        }
    }

    @AfterAll
    static void stop() throws Exception { System.out.println("SMALL wrong=" + wrong + " instanceThreadPairs=" + pairs.size()); pool.close(); server.stop(); }
}
