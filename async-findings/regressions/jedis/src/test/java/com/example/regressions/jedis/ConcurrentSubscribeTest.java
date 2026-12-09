package com.example.regressions.jedis;

// caught-by #1988: INVARIANT

import com.github.fppt.jedismock.RedisServer;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPubSub;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.net.InetAddress;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.jedis.Runs.causeChain;
import static com.example.regressions.jedis.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Jedis 8.1.0 {@code JedisPubSub}: {@code subscribe(channel)} called from several threads on one
 * live subscription silently loses commands, so the server never subscribes the channel and its
 * messages are never delivered (async-findings report 129, defect 1, #1988). Adding channels from
 * other threads while the listener thread blocks in {@code Jedis.subscribe} is how the class is
 * used. {@code JedisSafeAuthenticator.sendAndFlushCommand} takes its {@code commandSync} lock only
 * while a re-authentication token is pending; with none, every caller writes into the connection's
 * one {@code RedisOutputStream}, whose buffer and count are plain fields, and no call throws. The
 * report saw 289 to 336 of 400 or 401 commands reach the server, and 401 of 401 with a lock.
 *
 * <p>The server is jedis-mock, a Redis-protocol server in the test JVM on a loopback port, as in
 * the report; the report's patched-client run rules the mock out as the cause. Each round opens a
 * subscription of its own, and eight workers each call {@code subscribe} 50 times on it. The
 * invariant: every call that returned reached the server, so its {@code onSubscribe} confirmation
 * arrives (the round waits up to 20 s for all 400). The runner stops at the first failing round;
 * the cap is 20. The twin makes the same calls, each inside {@code synchronized (sub)}, the
 * report's control, and must see all 400 confirmed in each of 5 rounds.
 */
class ConcurrentSubscribeTest {

    private static final int THREADS = 8;
    private static final int CALLS = 50;
    private static final int PER_ROUND = THREADS * CALLS;

    /** One round's subscription: its listener thread, and the channels the server confirmed. */
    private static final class Subscription {
        final Set<String> confirmed = ConcurrentHashMap.newKeySet();
        final CountDownLatch all = new CountDownLatch(PER_ROUND);
        final CountDownLatch listening = new CountDownLatch(1);
        final Jedis jedis;
        final Thread listener;
        final JedisPubSub sub = new JedisPubSub() {
            @Override
            public void onSubscribe(String channel, int subscribedChannels) {
                if (channel.equals("base")) {
                    listening.countDown();
                } else if (confirmed.add(channel)) {
                    all.countDown();
                }
            }
        };

        Subscription(RedisServer server) {
            jedis = new Jedis(server.getHost(), server.getBindPort());
            listener = new Thread(() -> {
                try {
                    jedis.subscribe(sub, "base");
                } catch (RuntimeException closed) {
                    // the round closed the connection under a subscription that could not end
                }
            }, "jedis-subscriber");
            listener.setDaemon(true);
            listener.start();
        }

        void awaitListening() throws InterruptedException {
            if (!listening.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the subscription to base was never confirmed");
            }
        }

        void close() throws InterruptedException {
            try {
                sub.unsubscribe();
            } catch (RuntimeException ignored) {
                // a corrupted connection may refuse it; closing the socket below ends the listener
            }
            listener.join(5_000);
            jedis.close();
            listener.join(5_000);
        }
    }

    private static void run(boolean serialized, int rounds) throws Throwable {
        RedisServer server = RedisServer.newRedisServer(0, InetAddress.getLoopbackAddress()).start();
        AtomicInteger bodies = new AtomicInteger();
        Map<Integer, Subscription> subscriptions = new ConcurrentHashMap<>();
        try {
            AsyncTestRunner.run(config(THREADS, rounds).build(), () -> {
                int body = bodies.getAndIncrement();
                int round = body / THREADS;
                Subscription s = subscriptions.computeIfAbsent(round, r -> new Subscription(server));
                s.awaitListening();
                AsyncTestContext.rendezvous(); // every worker holds the live subscription
                int thrown = 0;
                for (int i = 0; i < CALLS; i++) {
                    String channel = "c" + body + "-" + i;
                    try {
                        if (serialized) {
                            synchronized (s.sub) {
                                s.sub.subscribe(channel);
                            }
                        } else {
                            s.sub.subscribe(channel);
                        }
                    } catch (RuntimeException e) {
                        thrown++;
                    }
                }
                AsyncTestContext.rendezvous(); // every subscribe call of the round has returned
                if (body % THREADS == 0) {
                    try {
                        boolean complete = s.all.await(20, TimeUnit.SECONDS);
                        int reached = s.confirmed.size();
                        if (!complete || thrown > 0) {
                            throw new AssertionError("only " + reached + " of " + PER_ROUND
                                    + " subscribe calls reached the server in round " + round
                                    + " (calls that threw on worker 0: " + thrown + ")");
                        }
                    } finally {
                        s.close();
                    }
                } else if (thrown > 0) {
                    throw new AssertionError(thrown + " subscribe calls threw in round " + round);
                }
            });
        } finally {
            for (Subscription s : subscriptions.values()) {
                s.close();
            }
            server.stop();
        }
    }

    @Test
    void concurrentSubscribeCallsOnOneSubscriptionLoseChannels() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false, 20));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("subscribe calls reached the server"), chain);
        System.out.println(chain.lines().filter(l -> l.contains("reached the server")).findFirst().orElse(chain));
    }

    @Test
    void subscribeCallsUnderOneLockAllReachTheServer() throws Throwable {
        run(true, 5);
    }
}
