package com.example;

import com.github.fppt.jedismock.RedisServer;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import redis.clients.jedis.*;
import se.deversity.asynctest.AsyncTest;

/** Eight workers call subscribe(channel) on ONE live JedisPubSub; every channel should reach the server. */
class PubSubTest {
    static RedisServer server; static JedisPubSub sub; static Thread subscriber;
    static final AtomicInteger seq = new AtomicInteger();
    static final Set<String> confirmed = ConcurrentHashMap.newKeySet();

    @BeforeAll
    static void start() throws Exception {
        server = RedisServer.newRedisServer().start();
        var first = new CountDownLatch(1);
        sub = new JedisPubSub() { @Override public void onSubscribe(String c, int n) { confirmed.add(c); first.countDown(); } };
        subscriber = new Thread(() -> { try (Jedis j = new Jedis(server.getHost(), server.getBindPort())) { j.subscribe(sub, "base"); } catch (Throwable t) { } });
        subscriber.start(); first.await();
    }

    @AsyncTest(threads = 8, invocations = 50, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
    void subscribeFromManyThreads() { sub.subscribe("ch" + seq.getAndIncrement()); }

    @AfterAll
    static void report() throws Exception {
        long end = System.currentTimeMillis() + 5000;
        while (confirmed.size() < seq.get() + 1 && System.currentTimeMillis() < end) Thread.sleep(20);
        int serverSide; try (Jedis j = new Jedis(server.getHost(), server.getBindPort())) { serverSide = j.pubsubChannels().size(); }
        System.out.println("RESULT subscribeCalls=" + seq + " confirmedByServer=" + (confirmed.size() - 1) + " serverChannels(minus base)=" + (serverSide - 1));
        sub.unsubscribe(); subscriber.join(5000); server.stop();
    }
}
