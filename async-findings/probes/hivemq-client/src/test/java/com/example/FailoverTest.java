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

/** Eight threads publish through a client that has just failed over to a broker with a smaller Receive Maximum. Fails on 1.4.2. */
class FailoverTest {
    static Broker first, second;
    static Proxy proxy;
    static Mqtt5AsyncClient client;
    static final AtomicInteger completed = new AtomicInteger();

    @BeforeAll
    static void failOver() throws Exception {
        first = new Broker(20);
        second = new Broker(5);
        proxy = new Proxy(first.port);
        client = MqttClient.builder().useMqttVersion5().identifier("pub").serverHost("127.0.0.1").serverPort(proxy.port())
                .automaticReconnectWithDefaultConfig().buildAsync();
        client.connectWith().cleanStart(false).sessionExpiryInterval(3600).send().get(20, TimeUnit.SECONDS);
        proxy.target = second.port;
        proxy.cut();
        Thread.sleep(500);
        while (!client.getState().isConnected()) Thread.sleep(50);
    }

    @AsyncTest(threads = 8, invocations = 5, detectAll = true, timeoutMs = 120_000)
    void publishCompletes() throws Exception {
        client.publishWith().topic("t").qos(MqttQos.AT_LEAST_ONCE).send().get(10, TimeUnit.SECONDS);
        completed.incrementAndGet();
    }

    @AfterAll
    static void stop() throws Exception {
        System.out.println("FAILOVER completed=" + completed + " of 40, state=" + client.getState());
        proxy.close();
        first.close();
        second.close();
    }
}
