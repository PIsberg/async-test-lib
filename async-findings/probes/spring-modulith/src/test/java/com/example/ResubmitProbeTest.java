package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.context.ConfigurableApplicationContext;
import se.deversity.asynctest.AsyncTest;

/**
 * Two application instances on one database. Every event fails on its first attempt. Eight threads
 * publish one event each per round and then resubmit the failed publications on one of the instances,
 * as two schedulers would. No publication may be handled successfully twice.
 */
class ResubmitProbeTest {
    static ConfigurableApplicationContext first, second;
    static final AtomicInteger orders = new AtomicInteger(), bodies = new AtomicInteger();
    static final Map<Long, AtomicInteger> attempts = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() {
        System.setProperty("org.springframework.boot.logging.LoggingSystem", "none");
        first = Shop.start("jdbc:h2:mem:probe;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000", "sa");
        second = Shop.start("jdbc:h2:mem:probe;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000", "sa");
        Shop.behaviour = order -> {
            if (attempts.computeIfAbsent(order, k -> new AtomicInteger()).incrementAndGet() == 1) throw new IllegalStateException("first attempt fails");
            Thread.sleep(50);
        };
    }

    @AsyncTest(threads = 8, invocations = 50, detectAll = true, timeoutMs = 60000)
    void resubmitWhilePublishing() {
        ConfigurableApplicationContext app = bodies.getAndIncrement() % 2 == 0 ? first : second;
        Shop.publish(app, orders.incrementAndGet());
        Shop.resubmitFailed(app);
    }

    @AfterAll
    static void verify() throws Exception {
        for (int i = 0; i < 5; i++) {
            Thread.sleep(500);
            Shop.resubmitFailed(first);
        }
        Thread.sleep(3000);
        long twice = Shop.shipped.values().stream().filter(n -> n.get() > 1).count();
        System.out.println("RESULT modulith events=" + orders.get() + " handled=" + Shop.shipped.size() + " handledMoreThanOnce=" + twice
                + " invocationsOverlapping=" + Shop.overlapping.get() + " " + Shop.statuses(first));
        assertEquals(0, twice, "publications handled successfully more than once");
    }
}
