package com.example;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * An ordinary consumer: one worker thread, {@code -Dwork} ms per message, then acknowledges it ({@code -Dmanual=false}:
 * the client acknowledges by itself). {@code -Dmessages}
 * QoS 1 messages wait for it; once it is working the connection is cut once ({@code -Dcut=false}: never).
 * -DreceiveMaximum=10 -Dmessages=40 -Dwork=1000 -Dwatch=120
 */
public final class SlowConsumer {
    public static void main(String[] args) throws Exception {
        int receiveMaximum = Integer.getInteger("receiveMaximum", 10), messages = Integer.getInteger("messages", 40);
        int work = Integer.getInteger("work", 1000), watch = Integer.getInteger("watch", 120);
        boolean cut = Boolean.parseBoolean(System.getProperty("cut", "true"));
        boolean manual = Boolean.parseBoolean(System.getProperty("manual", "true"));
        try (var broker = new Broker(); var proxy = new Proxy(broker.port)) {
            var disconnects = new AtomicInteger();
            Mqtt5AsyncClient subscriber = MqttClient.builder().useMqttVersion5().identifier("sub").serverHost("127.0.0.1")
                    .serverPort(proxy.port()).automaticReconnectWithDefaultConfig()
                    .addDisconnectedListener(c -> disconnects.incrementAndGet()).buildAsync();
            var calls = new AtomicInteger();
            var done = new ConcurrentHashMap<String, Integer>();
            var worker = Executors.newSingleThreadExecutor();
            subscriber.publishes(MqttGlobalPublishFilter.ALL, p -> {
                try {
                    Thread.sleep(work);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                calls.incrementAndGet();
                done.merge(new String(p.getPayloadAsBytes(), StandardCharsets.UTF_8), 1, Integer::sum);
                if (manual) p.acknowledge();
            }, worker, manual);
            subscriber.connectWith().cleanStart(false).sessionExpiryInterval(3600).restrictions().receiveMaximum(receiveMaximum)
                    .applyRestrictions().send().get(20, TimeUnit.SECONDS);
            subscriber.subscribeWith().topicFilter("jobs").qos(MqttQos.AT_LEAST_ONCE).send().get(20, TimeUnit.SECONDS);
            var publisher = MqttClient.builder().useMqttVersion5().identifier("pub").serverHost("127.0.0.1").serverPort(broker.port).buildBlocking();
            publisher.connect();
            for (int i = 0; i < messages; i++) publisher.toAsync().publishWith().topic("jobs").qos(MqttQos.AT_LEAST_ONCE).payload(("m" + i).getBytes(StandardCharsets.UTF_8)).send().get(20, TimeUnit.SECONDS);
            while (calls.get() < 2) Thread.sleep(10);
            disconnects.set(0);
            if (cut) proxy.cut();
            System.out.println("RESULT " + (manual ? "manual" : "automatic") + " acknowledgement, receiveMaximum=" + receiveMaximum + " messages=" + messages + " work=" + work + " ms, connection cut " + (cut ? "once" : "never"));
            for (int t = 10; t <= watch; t += 10) {
                Thread.sleep(10_000);
                int most = done.values().stream().mapToInt(Integer::intValue).max().orElse(0);
                System.out.println("RESULT t=" + t + " s handled=" + calls + " distinct=" + done.size() + "/" + messages + " most often one message=" + most + " disconnects=" + disconnects);
            }
        }
        System.exit(0);
    }
}
