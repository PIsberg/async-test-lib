package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/** Six callers per round pay or cancel one new order. At most one of them may be told its event was accepted. */
class OrderProbeTest {
    static final AtomicInteger turn = new AtomicInteger();
    static final ConcurrentHashMap<Integer, Orders.Order> orders = new ConcurrentHashMap<>();
    static final ConcurrentHashMap<Integer, AtomicInteger> accepted = new ConcurrentHashMap<>();

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 120_000)
    void payOrCancel() {
        int n = turn.getAndIncrement();
        int round = n / 6;
        Orders.Order order = orders.computeIfAbsent(round, r -> Orders.create());
        if (order.send(n % 2 == 0 ? Orders.E.PAY : Orders.E.CANCEL)) {
            accepted.computeIfAbsent(round, r -> new AtomicInteger()).incrementAndGet();
        }
    }

    @AfterAll
    static void oneAcceptedPerOrder() {
        long ranTwice = orders.values().stream().filter(o -> o.charged.get() + o.cancelled.get() != 1).count();
        assertEquals(0, ranTwice, "orders without exactly one applied event");
        long over = accepted.values().stream().filter(c -> c.get() > 1).count();
        assertEquals(0, over, "orders where more than one caller was told ACCEPTED, of " + accepted.size());
    }
}
