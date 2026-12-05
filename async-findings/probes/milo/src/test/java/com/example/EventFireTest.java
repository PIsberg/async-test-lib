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

/** Many server threads fire events at one event monitored item; every one must arrive once. */
class EventFireTest {
    static Opc opc;
    static final Events.Received received = new Events.Received();
    static final AtomicInteger fired = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        opc = new Opc();
        Events.subscribe(opc.client(opc.port), received);
    }

    @AsyncTest(threads = 8, invocations = 200, timeoutMs = 120_000)
    void fireFromManyThreads() {
        opc.fire("e" + fired.incrementAndGet() + "x");
    }

    @AfterAll
    static void everyEventArrivedOnce() throws Exception {
        Events.settle(received, fired.get(), 10);
        long twice = received.count.values().stream().filter(c -> c > 1).count();
        System.out.println("EVENTS fired=" + fired + " received=" + received.count.size() + " twice=" + twice + " lost callbacks=" + received.lost);
        opc.close();
        assertEquals(fired.get(), received.count.size());
        assertEquals(0, twice);
    }
}
