package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;

import com.github.fppt.jedismock.RedisServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.redisson.Redisson;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import se.deversity.asynctest.AsyncTest;

/** Six callers per round increment a plain int field under one RLock; the final count must be exact. */
class LockProbeTest {
    static RedisServer server;
    static RedissonClient client;
    static RLock lock;
    static int plain;
    static final AtomicInteger turn = new AtomicInteger();

    @BeforeAll
    static void open() throws Exception {
        server = RedisServer.newRedisServer().start();
        Config cfg = new Config();
        cfg.useSingleServer().setAddress("redis://" + server.getHost() + ":" + server.getBindPort());
        client = Redisson.create(cfg);
        lock = client.getLock("probe");
    }

    @AfterAll
    static void close() throws java.io.IOException {
        client.shutdown();
        server.stop();
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 60_000)
    void sixCallersIncrementUnderOneLock() {
        turn.getAndIncrement();
        lock.lock();
        try {
            plain = plain + 1;
        } finally {
            lock.unlock();
        }
    }

    @AfterAll
    static void exactCount() {
        assertEquals(turn.get(), plain, "plain counter under RLock");
    }
}
