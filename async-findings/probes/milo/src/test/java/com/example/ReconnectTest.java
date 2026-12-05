package com.example;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.subscriptions.*;
import org.eclipse.milo.opcua.stack.core.types.builtin.*;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;

/**
 * The two reconnect findings under @AsyncTest with detectAll. Both fail on 1.1.8 by their own assertion; what is of
 * interest is whether any detector names the cause. The loss one depends on timing and does not fail every run.
 */
class ReconnectTest {
    static Opc opc;
    static Proxy proxy;
    static Events.Received received;
    static final AtomicInteger roles = new AtomicInteger(), running = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        opc = new Opc();
        proxy = new Proxy(opc.port);
    }

    private static void cut(long downMillis) throws InterruptedException {
        proxy.down = true;
        proxy.cut();
        Thread.sleep(downMillis);
        proxy.down = false;
    }

    @AsyncTest(threads = 2, invocations = 1, detectAll = true, timeoutMs = 120_000)
    void eventAfterAReconnectArrivesWithinFiveSeconds() throws Exception {
        if (roles.incrementAndGet() % 2 == 0) return;
        var got = new Events.Received();
        var subscription = Events.subscribe(opc.client(proxy.port()), got);
        Thread.sleep(3000);
        cut(300);
        Thread.sleep(5000);
        long start = System.nanoTime();
        opc.fire("late-0");
        while (!got.count.containsKey("late-0") && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(40)) Thread.sleep(10);
        long ms = (System.nanoTime() - start) / 1_000_000;
        System.out.println("RECONNECT delivered=" + got.count.containsKey("late-0") + " after " + ms + " ms");
        subscription.delete();
        assertTrue(got.count.containsKey("late-0") && ms < 5000, "delivered after " + ms + " ms");
    }

    @AsyncTest(threads = 8, invocations = 1, detectAll = true, timeoutMs = 200_000)
    void repeatedCutsUnderLoadLoseNothing() throws Exception {
        if (running.compareAndSet(0, 1)) {
            received = new Events.Received();
            Events.subscribe(opc.client(proxy.port()), received);
            running.set(2);
        }
        while (running.get() < 2) Thread.sleep(10);
        int me = running.incrementAndGet() - 3;
        if (me == 0) {
            for (int i = 0; i < 7; i++) {
                Thread.sleep(1500);
                cut(300);
            }
            return;
        }
        for (int n = 0; n < 6000; n++) {
            opc.fire("c" + me + "-" + n);
            for (long next = System.nanoTime() + 1_500_000L; System.nanoTime() < next; ) Thread.onSpinWait();
        }
        if (me == 1) {
            Thread.sleep(20_000);
            int want = 7 * 6000;
            Events.settle(received, want, 30);
            System.out.println("LOSS fired=" + want + " received=" + received.count.size() + " lost callbacks=" + received.lost);
            assertTrue(received.lost.sum() == 0, "onNotificationDataLost called " + received.lost + " times");
        }
    }

    @AfterAll
    static void stop() throws Exception {
        proxy.close();
        opc.close();
    }
}
