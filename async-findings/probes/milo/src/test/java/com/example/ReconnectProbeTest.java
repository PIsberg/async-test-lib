package com.example;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Three clients, each with its own subscription to server events, connect through a forwarder. The connection is cut
 * for 300 ms; every client reconnects and reactivates its session. 5 s later the server fires one event, and every
 * client must see it within 5 s. Fails on 1.1.8 (about 20 s).
 */
class ReconnectProbeTest {
    static final int CLIENTS = 3;
    static final CyclicBarrier phase = new CyclicBarrier(CLIENTS);
    static final AtomicInteger roles = new AtomicInteger();
    static Opc opc;
    static Proxy proxy;

    @BeforeAll
    static void start() throws Exception {
        opc = new Opc();
        proxy = new Proxy(opc.port);
    }

    @AsyncTest(threads = CLIENTS, invocations = 1, timeoutMs = 180_000)
    void everyClientSeesTheFirstEventAfterAReconnect() throws Exception {
        int me = roles.getAndIncrement();
        var got = new Events.Received();
        var subscription = Events.subscribe(opc.client(proxy.port()), got);
        phase.await(30, TimeUnit.SECONDS);              // every client subscribed
        if (me == 0) {
            Thread.sleep(3000);
            proxy.down = true;
            proxy.cut();
            Thread.sleep(300);
            proxy.down = false;
        }
        phase.await(30, TimeUnit.SECONDS);              // the cut is over, the clients reconnect
        Thread.sleep(5000);
        if (me == 0) opc.fire("after-cut");
        phase.await(30, TimeUnit.SECONDS);
        long start = System.nanoTime();
        while (!got.count.containsKey("after-cut") && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(40)) Thread.sleep(10);
        long ms = (System.nanoTime() - start) / 1_000_000;
        System.out.println("RESULT client " + me + " delivered=" + got.count.containsKey("after-cut") + " after " + ms + " ms");
        subscription.delete();
        assertTrue(got.count.containsKey("after-cut") && ms < 5000, "client " + me + ": event delivered after " + ms + " ms");
    }

    @AfterAll
    static void stop() throws Exception {
        proxy.close();
        opc.close();
    }
}
