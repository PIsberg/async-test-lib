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

/** One client shared by many threads: each writes its own node and reads it back, and makes and deletes subscriptions. */
class SharedClientTest {
    static Opc opc;
    static OpcUaClient client;
    static final Map<Long, NodeId> nodes = new ConcurrentHashMap<>();
    static final AtomicInteger turn = new AtomicInteger(), done = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        opc = new Opc();
        client = opc.client(opc.port);
    }

    @AsyncTest(threads = 8, invocations = 50, timeoutMs = 180_000)
    void writeReadSubscribe() throws Exception {
        NodeId node = nodes.computeIfAbsent(Thread.currentThread().threadId(),
                id -> opc.namespace.variable("w" + id, new Variant(0)).getNodeId());
        int n = turn.incrementAndGet();
        StatusCode wrote = client.writeValues(List.of(node), List.of(DataValue.valueOnly(new Variant(n)))).get(0);
        assertTrue(wrote.isGood(), String.valueOf(wrote));
        assertEquals(n, client.readValue(0, TimestampsToReturn.Both, node).value().value());
        if (n % 8 == 0) {
            var seen = new CompletableFuture<Object>();
            var subscription = new OpcUaSubscription(client, 100.0);
            subscription.create();
            var item = OpcUaMonitoredItem.newDataItem(node);
            item.setDataValueListener((i, value) -> seen.complete(value.value().value()));
            subscription.addMonitoredItem(item);
            subscription.synchronizeMonitoredItems();
            assertEquals(n, seen.get(20, TimeUnit.SECONDS));
            subscription.delete();
            done.incrementAndGet();
        }
    }

    @AfterAll
    static void stop() {
        System.out.println("SHARED turns=" + turn + " subscriptions made and deleted=" + done);
        opc.close();
    }
}
