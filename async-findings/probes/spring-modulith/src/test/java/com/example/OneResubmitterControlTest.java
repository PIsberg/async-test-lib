package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.context.ConfigurableApplicationContext;
import se.deversity.asynctest.AsyncTest;

/** Control for {@link ResubmitProbeTest}: the same load with the resubmissions made one at a time. */
class OneResubmitterControlTest {
    static ConfigurableApplicationContext first, second;
    static final AtomicInteger orders = new AtomicInteger(), bodies = new AtomicInteger();
    static final Map<Long, AtomicInteger> attempts = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() {
        System.setProperty("org.springframework.boot.logging.LoggingSystem", "none");
        first = Shop.start("jdbc:h2:mem:control;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000", "sa");
        second = Shop.start("jdbc:h2:mem:control;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000", "sa");
        Shop.behaviour = order -> {
            if (attempts.computeIfAbsent(order, k -> new AtomicInteger()).incrementAndGet() == 1) throw new IllegalStateException("first attempt fails");
            Thread.sleep(50);
        };
    }

    @AsyncTest(threads = 8, invocations = 50, detectAll = true, timeoutMs = 60000)
    void resubmitWhilePublishing() {
        ConfigurableApplicationContext app = bodies.getAndIncrement() % 2 == 0 ? first : second;
        Shop.publish(app, orders.incrementAndGet());
        synchronized (OneResubmitterControlTest.class) {
            Shop.resubmitFailed(app);
        }
    }

    @AfterAll
    static void verify() throws Exception {
        for (int i = 0; i < 5; i++) {
            Thread.sleep(500);
            Shop.resubmitFailed(first);
        }
        Thread.sleep(3000);
        long twice = Shop.shipped.values().stream().filter(n -> n.get() > 1).count();
        System.out.println("CONTROL modulith events=" + orders.get() + " handled=" + Shop.shipped.size() + " handledMoreThanOnce=" + twice
                + " invocationsOverlapping=" + Shop.overlapping.get() + " " + Shop.statuses(first));
        assertEquals(0, twice, "publications handled successfully more than once");
    }
}
