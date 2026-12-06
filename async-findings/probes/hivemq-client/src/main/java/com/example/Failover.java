package com.example;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import java.util.*;
import java.util.concurrent.*;

/**
 * One address, two real brokers behind it: the client publishes to the first, the connection is cut, and it reconnects to
 * the second, which announces its own Receive Maximum (a restart with new settings, a failover to a smaller node).
 * -Dfirst=20 -Dsecond=5 -Dmessages=100
 */
public final class Failover {
    public static void main(String[] args) throws Exception {
        int first = Integer.getInteger("first", 20), second = Integer.getInteger("second", 5);
        int messages = Integer.getInteger("messages", 100);
        try (var a = new Broker(first); var b = new Broker(second); var proxy = new Proxy(a.port)) {
            Mqtt5AsyncClient client = MqttClient.builder().useMqttVersion5().identifier("pub").serverHost("127.0.0.1")
                    .serverPort(proxy.port()).automaticReconnectWithDefaultConfig()
                    .addConnectedListener(c -> System.out.println("RESULT   connected")).buildAsync();
            var ack = client.connectWith().cleanStart(false).sessionExpiryInterval(3600).send().get(20, TimeUnit.SECONDS);
            System.out.println("RESULT first broker announces Receive Maximum " + ack.getRestrictions().getReceiveMaximum());
            System.out.println("RESULT   before the switch: " + batch(client, messages));
            proxy.target = b.port;
            proxy.cut();
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            Thread.sleep(500);
            while (!client.getState().isConnected() && System.nanoTime() < end) Thread.sleep(50);
            System.out.println("RESULT second broker is configured with " + second);
            for (int i = 1; i <= 3; i++) {
                System.out.println("RESULT   after the switch, batch " + i + ": " + batch(client, messages) + ", state " + client.getState());
            }
        }
        System.exit(0);
    }

    private static String batch(Mqtt5AsyncClient client, int messages) throws InterruptedException {
        var futures = new ArrayList<CompletableFuture<?>>();
        var all = new CountDownLatch(messages);
        // send() can block its caller, so it is not called from this thread
        var sender = new Thread(() -> {
            for (int i = 0; i < messages; i++) client.publishWith().topic("t").qos(MqttQos.AT_LEAST_ONCE).send().whenComplete((r, e) -> all.countDown());
        });
        sender.setDaemon(true);
        sender.start();
        all.await(15, TimeUnit.SECONDS);
        return "published " + messages + ", completed " + (messages - all.getCount()) + " within 15 s";
    }
}
