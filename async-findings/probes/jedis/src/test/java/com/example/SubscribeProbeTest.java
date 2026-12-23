package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.fppt.jedismock.RedisServer;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPubSub;
import se.deversity.asynctest.AsyncTest;

/**
 * One listener thread blocks in Jedis.subscribe(pubSub, "base"). 8 threads released together each add a channel with
 * pubSub.subscribe(channel), the documented way to add channels to a live subscription, for 50 rounds. Every channel
 * must reach the server. Fails on 8.1.0.
 */
class SubscribeProbeTest {
    static RedisServer server;
    static JedisPubSub pubSub;
    static Thread listener;
    static final AtomicInteger calls = new AtomicInteger();
    static final Set<String> confirmed = ConcurrentHashMap.newKeySet();

    @BeforeAll
    static void start() throws Exception {
        server = RedisServer.newRedisServer().start();
        CountDownLatch first = new CountDownLatch(1);
        pubSub = new JedisPubSub() {
            @Override
            public void onSubscribe(String channel, int subscribedChannels) {
                confirmed.add(channel);
                first.countDown();
            }
        };
        listener = new Thread(() -> {
            try (Jedis jedis = new Jedis(server.getHost(), server.getBindPort())) {
                jedis.subscribe(pubSub, "base");
            }
        });
        listener.start();
        first.await();
    }

    @AsyncTest(threads = 8, invocations = 50, timeoutMs = 120_000, useVirtualThreads = false)
    void addChannelsFromManyThreads() {
        pubSub.subscribe("ch" + calls.getAndIncrement());
    }

    @AfterAll
    static void verify() throws Exception {
        long end = System.currentTimeMillis() + 5000;
        while (confirmed.size() < calls.get() + 1 && System.currentTimeMillis() < end) Thread.sleep(20);
        int onServer;
        try (Jedis jedis = new Jedis(server.getHost(), server.getBindPort())) {
            onServer = jedis.pubsubChannels().size() - 1; // minus "base"
        }
        System.out.println("RESULT subscribe calls=" + calls + " confirmed by the server=" + (confirmed.size() - 1) + " channels on the server=" + onServer);
        pubSub.unsubscribe();
        listener.join(5000);
        server.stop();
        assertEquals(calls.get(), onServer, "channels that reached the server");
    }
}
