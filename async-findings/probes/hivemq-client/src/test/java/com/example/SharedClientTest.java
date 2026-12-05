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

/** One publishing and one subscribing client shared by many threads, with subscriptions made and removed meanwhile. */
class SharedClientTest {
    static Broker broker;
    static Mqtt5AsyncClient publisher, subscriber;
    static final Map<String, Integer> got = new ConcurrentHashMap<>();
    static final AtomicInteger sent = new AtomicInteger(), churned = new AtomicInteger();

    private static Mqtt5AsyncClient client(String id) throws Exception {
        var c = MqttClient.builder().useMqttVersion5().identifier(id).serverHost("127.0.0.1").serverPort(broker.port).buildAsync();
        c.connect().get(20, TimeUnit.SECONDS);
        return c;
    }

    @BeforeAll
    static void start() throws Exception {
        broker = new Broker();
        publisher = client("pub");
        subscriber = client("sub");
        subscriber.subscribeWith().topicFilter("jobs/#").qos(MqttQos.EXACTLY_ONCE)
                .callback(p -> got.merge(new String(p.getPayloadAsBytes(), StandardCharsets.UTF_8), 1, Integer::sum)).send().get(20, TimeUnit.SECONDS);
    }

    @AsyncTest(threads = 8, invocations = 100, timeoutMs = 180_000)
    void publishAndChurn() throws Exception {
        int n = sent.incrementAndGet();
        publisher.publishWith().topic("jobs/" + n % 7).qos(MqttQos.fromCode(1 + n % 2))
                .payload(("n" + n).getBytes(StandardCharsets.UTF_8)).send().get(30, TimeUnit.SECONDS);
        if (n % 5 == 0) {
            String topic = "other/" + Thread.currentThread().threadId();
            subscriber.subscribeWith().topicFilter(topic).qos(MqttQos.AT_LEAST_ONCE).callback(p -> { }).send().get(30, TimeUnit.SECONDS);
            subscriber.unsubscribeWith().topicFilter(topic).send().get(30, TimeUnit.SECONDS);
            churned.incrementAndGet();
        }
    }

    @AfterAll
    static void everythingArrived() throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (got.size() < sent.get() && System.nanoTime() < end) Thread.sleep(50);
        long twice = got.values().stream().filter(c -> c > 1).count();
        System.out.println("SHARED published=" + sent + " received=" + got.size() + " twice=" + twice + " subscribe/unsubscribe pairs=" + churned);
        subscriber.disconnect();
        publisher.disconnect();
        broker.close();
        assertEquals(sent.get(), got.size());
        assertEquals(0, twice);
    }
}
