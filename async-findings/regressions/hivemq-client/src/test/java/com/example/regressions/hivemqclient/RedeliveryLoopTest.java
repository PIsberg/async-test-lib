package com.example.regressions.hivemqclient;

// caught-by #1951: SPEC AsyncAssert.assertSettles

import com.example.regressions.usefulness.Usefulness;
import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.Mqtt5BlockingClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncAssert;
import se.deversity.asynctest.LoopbackLink;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.hivemqclient.Runs.causeChain;
import static com.example.regressions.hivemqclient.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HiveMQ MQTT client 1.4.2: one cut connection becomes an endless reconnect loop (#1951). The subscriber
 * holds as many unacknowledged QoS 1 messages as its Receive Maximum allows when the connection drops.
 * The broker redelivers them on the resumed session, as it must; the client queues the copies beside the
 * originals, finds more messages in flight than it allows, and disconnects itself with
 * {@code Received more QoS 1 and/or 2 PUBLISHes than allowed by receive maximum}. It reconnects, and the
 * broker redelivers again, about once a second for as long as the application is busy.
 *
 * <p>The check is {@link AsyncAssert#assertSettles} over {@link LoopbackLink#connections()}: one cut has
 * to come to rest. The twin differs in one thing: the application acknowledges each message as it comes,
 * so nothing is redelivered. Both check that every message arrived before the cut.
 */
class RedeliveryLoopTest {

    private static final int RECEIVE_MAXIMUM = 10;

    private static Broker broker;
    private static final AtomicInteger RUNS = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        broker = new Broker();
    }

    @AfterAll
    static void stop() throws Exception {
        broker.close();
    }

    /** Connects on the session the broker keeps, so what it holds unacknowledged is redelivered. */
    private static void connect(Mqtt5AsyncClient subscriber) throws Exception {
        subscriber.connectWith().cleanStart(false).sessionExpiryInterval(3600)
                .restrictions().receiveMaximum(RECEIVE_MAXIMUM).applyRestrictions()
                .send().get(20, TimeUnit.SECONDS);
    }

    private static void run(boolean acknowledge) throws Throwable {
        Usefulness.run(config(1, 1).build(), () -> {
            String run = "r" + RUNS.incrementAndGet();
            Set<String> received = ConcurrentHashMap.newKeySet();
            Mqtt5BlockingClient publisher = MqttClient.builder().useMqttVersion5().identifier(run + "-pub")
                    .serverHost("127.0.0.1").serverPort(broker.port).buildBlocking();
            try (LoopbackLink link = LoopbackLink.to(broker.port)) {
                Mqtt5AsyncClient subscriber = MqttClient.builder().useMqttVersion5().identifier(run + "-sub")
                        .serverHost("127.0.0.1").serverPort(link.port()).automaticReconnectWithDefaultConfig().buildAsync();
                subscriber.publishes(MqttGlobalPublishFilter.ALL, message -> {
                    received.add(new String(message.getPayloadAsBytes()));
                    if (acknowledge) {
                        message.acknowledge();
                    }
                }, true);
                try {
                    connect(subscriber);
                    subscriber.subscribeWith().topicFilter(run).qos(MqttQos.AT_LEAST_ONCE).send().get(20, TimeUnit.SECONDS);
                    // Published while the subscriber is away, so the broker hands them over together.
                    subscriber.disconnect().get(20, TimeUnit.SECONDS);
                    publisher.connect();
                    for (int i = 0; i < RECEIVE_MAXIMUM; i++) {
                        publisher.publishWith().topic(run).qos(MqttQos.AT_LEAST_ONCE).payload(("m" + i).getBytes()).send();
                    }
                    connect(subscriber);
                    AsyncAssert.awaitUntil(() -> received.size() == RECEIVE_MAXIMUM, Duration.ofSeconds(60));
                    Thread.sleep(1_000); // the twin's acknowledgements reach the broker

                    if (link.cut() == 0) {
                        throw new IllegalStateException("the cut met no connection: the client is not connected through the link");
                    }
                    AsyncAssert.assertSettles("connections of the subscriber", link::connections,
                            Duration.ofSeconds(8), Duration.ofSeconds(24));
                } finally {
                    subscriber.disconnect();
                }
            } finally {
                publisher.disconnect();
            }
        });
    }

    @Test
    @Tag("async-finding-1951")
    void aCutWhileMessagesAreHeldNeverComesToRest() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("connections of the subscriber did not settle within 24000 ms"), chain);
    }

    @Test
    void aCutWithNothingHeldCostsOneReconnect() throws Throwable {
        run(true);
    }
}
