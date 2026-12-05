package com.example;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * A persistent-session subscriber that acknowledges by hand is holding {@code -Dheld} QoS 1 messages when the connection
 * is cut once. The broker redelivers them. The application stays busy for {@code -Dbusy} seconds, then acknowledges
 * everything it was given, and from then on acknowledges at once.
 * -DreceiveMaximum=10 -Dheld=10 -Dbusy=30 -Dqos=1 -Dmanual=true
 * -Dmanual=false: the client acknowledges by itself; the application's callback is stuck on the first message for the busy time.
 */
public final class Redelivery {
    public static void main(String[] args) throws Exception {
        scenario();
        System.exit(0);
    }

    /** Runs the scenario and returns how often the client was disconnected while the application was busy. */
    public static int scenario() throws Exception {
        int atBusyEnd;
        int receiveMaximum = Integer.getInteger("receiveMaximum", 10), held = Integer.getInteger("held", receiveMaximum);
        int busy = Integer.getInteger("busy", 30);
        MqttQos qos = MqttQos.fromCode(Integer.getInteger("qos", 1));
        boolean manual = Boolean.parseBoolean(System.getProperty("manual", "true"));
        long t0 = System.nanoTime();
        try (var broker = new Broker(); var proxy = new Proxy(broker.port)) {
            var disconnects = new ConcurrentLinkedQueue<String>();
            var connects = new AtomicInteger();
            Mqtt5AsyncClient subscriber = MqttClient.builder().useMqttVersion5().identifier("sub").serverHost("127.0.0.1")
                    .serverPort(proxy.port()).automaticReconnectWithDefaultConfig()
                    .addConnectedListener(c -> connects.incrementAndGet())
                    .addDisconnectedListener(c -> disconnects.add("+" + (System.nanoTime() - t0) / 1_000_000 + " ms " + c.getSource() + ": " + c.getCause().getMessage()))
                    .buildAsync();
            var waiting = new ConcurrentLinkedQueue<Mqtt5Publish>();
            var got = new ConcurrentHashMap<String, Integer>();
            var released = new AtomicBoolean();
            var worker = Executors.newSingleThreadExecutor();
            var free = new CountDownLatch(1);
            if (manual) {
                subscriber.publishes(MqttGlobalPublishFilter.ALL, p -> {
                    got.merge(text(p), 1, Integer::sum);
                    if (released.get()) p.acknowledge();
                    else waiting.add(p);
                }, true);
            } else {
                subscriber.publishes(MqttGlobalPublishFilter.ALL, p -> {
                    got.merge(text(p), 1, Integer::sum);
                    try {
                        free.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }, worker);
            }
            subscriber.connectWith().cleanStart(false).sessionExpiryInterval(3600).restrictions().receiveMaximum(receiveMaximum)
                    .applyRestrictions().send().get(20, TimeUnit.SECONDS);
            subscriber.subscribeWith().topicFilter("jobs").qos(qos).send().get(20, TimeUnit.SECONDS);
            var publisher = MqttClient.builder().useMqttVersion5().identifier("pub").serverHost("127.0.0.1").serverPort(broker.port).buildBlocking();
            publisher.connect();
            // published while the subscriber is away, so that the broker hands them over together when it is back
            proxy.down = true;
            proxy.cut();
            await(() -> !subscriber.getState().isConnected(), 10);
            Thread.sleep(1000);
            for (int i = 0; i < held; i++) publish(publisher.toAsync(), "held-" + i, qos);
            proxy.down = false;
            await(() -> got.size() == (manual ? held : 1), Integer.getInteger("fill", 60));
            Thread.sleep(2000);
            disconnects.clear();
            connects.set(0);
            System.out.println("RESULT application was given " + got.size() + " of " + held + ", none acknowledged yet; cutting the connection once");
            proxy.cut();
            Thread.sleep(busy * 1000L);
            System.out.println("RESULT after " + busy + " s busy: disconnects=" + disconnects.size() + " connects=" + connects + " state=" + subscriber.getState());
            disconnects.stream().limit(6).forEach(d -> System.out.println("RESULT   " + d));
            int before = disconnects.size();
            atBusyEnd = before;
            released.set(true);
            free.countDown();
            for (Mqtt5Publish p; (p = waiting.poll()) != null; ) p.acknowledge();
            for (int i = 0; i < 20; i++) publish(publisher.toAsync(), "new-" + i, qos);
            long start = System.nanoTime();
            await(() -> got.size() == held + 20, 180);
            for (Mqtt5Publish p; (p = waiting.poll()) != null; ) p.acknowledge();
            Thread.sleep(2000);
            long fresh = got.keySet().stream().filter(k -> k.startsWith("new-")).count();
            System.out.println("RESULT   held received " + got.keySet().stream().filter(k -> k.startsWith("held")).count() + "/" + held);
            System.out.println("RESULT after acknowledging: new messages " + fresh + "/20 in " + (System.nanoTime() - start) / 1_000_000 + " ms, further disconnects="
                    + (disconnects.size() - before) + ", held delivered more than once=" + got.entrySet().stream().filter(e -> e.getKey().startsWith("held") && e.getValue() > 1).count()
                    + ", state=" + subscriber.getState());
            subscriber.disconnect();
            publisher.disconnect();
            worker.shutdownNow();
        }
        return atBusyEnd;
    }

    private static void publish(Mqtt5AsyncClient publisher, String text, MqttQos qos) throws Exception {
        publisher.publishWith().topic("jobs").qos(qos).payload(text.getBytes(StandardCharsets.UTF_8)).send().get(20, TimeUnit.SECONDS);
    }

    private static String text(Mqtt5Publish p) {
        return new String(p.getPayloadAsBytes(), StandardCharsets.UTF_8);
    }

    private static void await(java.util.function.BooleanSupplier done, int seconds) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!done.getAsBoolean() && System.nanoTime() < end) Thread.sleep(20);
    }
}
