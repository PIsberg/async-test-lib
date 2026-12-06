package com.example;

import static org.junit.jupiter.api.Assertions.*;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;

/** The redelivery loop under @AsyncTest with detectAll: one thread runs the scenario. Fails on 1.4.2 by its own assertion. */
class RedeliveryTest {
    static final AtomicInteger roles = new AtomicInteger();

    @AsyncTest(threads = 2, invocations = 1, detectAll = true, timeoutMs = 200_000)
    void oneConnectionCutCausesOneReconnect() throws Exception {
        if (roles.incrementAndGet() % 2 == 0) return;
        System.setProperty("busy", "15");
        int disconnects = Redelivery.scenario();
        System.out.println("REDELIVERY disconnects=" + disconnects);
        assertTrue(disconnects <= 2, "one cut, " + disconnects + " disconnects in 15 s");
    }
}
