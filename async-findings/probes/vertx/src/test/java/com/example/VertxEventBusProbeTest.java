package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.vertx.core.Vertx;
import io.vertx.core.shareddata.LocalMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants: every eventBus().send from a non-Vert.x thread is delivered exactly once to the one consumer, and
 * the consumer never runs on two threads at once; the local async counter counts every increment; a LocalMap
 * putIfAbsent has one winner per key.
 */
class VertxEventBusProbeTest {
    private Vertx vertx;
    private final Map<Integer, AtomicInteger> received = new ConcurrentHashMap<>();
    private final AtomicInteger inConsumer = new AtomicInteger();
    private final AtomicInteger overlaps = new AtomicInteger();
    private final AtomicInteger sent = new AtomicInteger();
    private final AtomicInteger increments = new AtomicInteger();
    private final AtomicInteger winners = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();
    private LocalMap<Integer, Integer> map;

    @BeforeEach
    void setUp() throws Exception {
        vertx = Vertx.vertx();
        vertx.eventBus().<Integer>consumer("probe", msg -> {
            if (inConsumer.incrementAndGet() > 1) overlaps.incrementAndGet();
            received.computeIfAbsent(msg.body(), k -> new AtomicInteger()).incrementAndGet();
            inConsumer.decrementAndGet();
        }).completion().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        map = vertx.sharedData().getLocalMap("probe");
    }

    @AfterEach
    void tearDown() throws Exception {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (received.size() < sent.get() && System.nanoTime() < deadline) Thread.sleep(20);
        long counter = vertx.sharedData().getLocalCounter("probe").compose(c -> c.get())
                .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        int mapSize = map.size();
        int twice = (int) received.values().stream().filter(n -> n.get() > 1).count();
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertEquals(0, errors.get(), "calls that threw");
        assertEquals(sent.get(), received.size(), "messages delivered");
        assertEquals(0, twice, "messages delivered twice");
        assertEquals(0, overlaps.get(), "consumer ran on two threads at once");
        assertEquals(increments.get(), counter, "local counter increments");
        assertEquals(winners.get(), mapSize, "LocalMap putIfAbsent winners vs size");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void sendCountPut() {
        try {
            vertx.eventBus().send("probe", sent.incrementAndGet());
            vertx.sharedData().getLocalCounter("probe").compose(c -> c.incrementAndGet())
                    .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            increments.incrementAndGet();
            int k = ThreadLocalRandom.current().nextInt(64);
            if (map.putIfAbsent(k, k) == null) winners.incrementAndGet();
        } catch (Exception e) {
            errors.incrementAndGet();
            e.printStackTrace();
        }
    }
}
