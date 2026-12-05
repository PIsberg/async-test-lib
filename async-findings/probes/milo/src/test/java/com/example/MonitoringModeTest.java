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

/** Events fire while the client switches the item off and on again; afterwards the item must still report. */
class MonitoringModeTest {
    static Opc opc;
    static OpcUaClient client;
    static OpcUaSubscription subscription;
    static final Events.Received received = new Events.Received();
    static final AtomicInteger turn = new AtomicInteger(), switches = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        opc = new Opc();
        client = opc.client(opc.port);
        subscription = Events.subscribe(client, received);
    }

    @AsyncTest(threads = 8, invocations = 100, timeoutMs = 180_000)
    void fireWhileSwitching() throws Exception {
        int n = turn.incrementAndGet();
        if (n % 40 == 0) {
            var item = subscription.getMonitoredItems().get(0);
            var mode = switches.incrementAndGet() % 2 == 0 ? MonitoringMode.Reporting : MonitoringMode.Disabled;
            var result = client.setMonitoringMode(subscription.getSubscriptionId().orElseThrow(), mode,
                    List.of(item.getMonitoredItemId().orElseThrow()));
            assertTrue(result.getResults()[0].isGood(), String.valueOf(result.getResults()[0]));
        } else {
            opc.fire("m" + n + "x");
        }
    }

    @AfterAll
    static void stillReports() throws Exception {
        client.setMonitoringMode(subscription.getSubscriptionId().orElseThrow(), MonitoringMode.Reporting,
                List.of(subscription.getMonitoredItems().get(0).getMonitoredItemId().orElseThrow()));
        opc.fire("sentinel-0");
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!received.count.containsKey("sentinel-0") && System.nanoTime() < end) Thread.sleep(50);
        System.out.println("MODE switches=" + switches + " received=" + received.count.size() + " sentinel=" + received.count.containsKey("sentinel-0"));
        opc.close();
        assertTrue(received.count.containsKey("sentinel-0"));
    }
}
