package com.example;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Publishing across a reconnect to a broker that then announces a different Receive Maximum. The broker is a stub that
 * speaks just enough MQTT 5: on the first connection it announces {@code -Dfirst} and acknowledges nothing; on later ones
 * it announces {@code -Dsecond}, says the session is still there ({@code -Dsession=false}: gone) and acknowledges every
 * PUBLISH 20 ms after it arrives.
 * -Dfirst=10 -Dsecond=3 -Dsent=5 -Dqueued=5 -Dlater=5
 */
public final class ShrinkingWindow {
    static volatile boolean down, acking;
    static volatile Socket current;
    static final Set<String> received = ConcurrentHashMap.newKeySet();
    static final AtomicInteger connections = new AtomicInteger();

    public static void main(String[] args) throws Exception {
        int first = Integer.getInteger("first", 10), second = Integer.getInteger("second", 3);
        int sent = Integer.getInteger("sent", 5), queued = Integer.getInteger("queued", 5), later = Integer.getInteger("later", 5);
        boolean session = Boolean.parseBoolean(System.getProperty("session", "true"));
        var server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        var acks = Executors.newSingleThreadScheduledExecutor();
        daemon(() -> {
            while (true) {
                Socket s = server.accept();
                if (down) {
                    s.close();
                    continue;
                }
                current = s;
                int n = connections.incrementAndGet();
                daemon(() -> serve(s, n == 1 ? first : second, n > 1 && session, acks));
            }
        });
        Mqtt5AsyncClient client = MqttClient.builder().useMqttVersion5().identifier("pub").serverHost("127.0.0.1")
                .serverPort(server.getLocalPort()).automaticReconnectWithDefaultConfig().buildAsync();
        client.connectWith().cleanStart(false).sessionExpiryInterval(3600).send().get(20, TimeUnit.SECONDS);
        var futures = new LinkedHashMap<String, CompletableFuture<?>>();
        for (int i = 0; i < sent; i++) publish(client, "sent-" + i, futures);
        await(() -> received.size() == sent, 10);
        down = true;
        current.close();
        await(() -> !client.getState().isConnected(), 10);
        for (int i = 0; i < queued; i++) publish(client, "queued-" + i, futures);
        Thread.sleep(500);
        acking = true;
        down = false;
        await(() -> client.getState().isConnected(), 30);
        Thread.sleep(3000);
        for (int i = 0; i < later; i++) publish(client, "later-" + i, futures);
        Thread.sleep(Integer.getInteger("wait", 30) * 1000L);
        System.out.println("RESULT Receive Maximum " + first + " then " + second + ", session " + (session ? "resumed" : "gone")
                + ": sent before the cut=" + sent + " published while away=" + queued + " published after=" + later);
        for (String kind : new String[] {"sent", "queued", "later"}) {
            var of = futures.entrySet().stream().filter(e -> e.getKey().startsWith(kind)).toList();
            System.out.println("RESULT   " + kind + ": reached the broker " + of.stream().filter(e -> received.contains(e.getKey())).count() + "/" + of.size()
                    + ", future completed " + of.stream().filter(e -> e.getValue().isDone()).count() + "/" + of.size()
                    + ", failed " + of.stream().filter(e -> e.getValue().isCompletedExceptionally()).count());
        }
        System.out.println("RESULT   state " + client.getState() + ", connections " + connections);
        if (Boolean.getBoolean("recut")) {
            current.close();
            Thread.sleep(10_000);
            System.out.println("RESULT   after another cut: futures completed " + futures.values().stream().filter(CompletableFuture::isDone).count() + "/" + futures.size()
                    + ", state " + client.getState() + ", connections " + connections);
        }
        System.exit(0);
    }

    private static void publish(Mqtt5AsyncClient client, String text, Map<String, CompletableFuture<?>> futures) {
        futures.put(text, client.publishWith().topic("t").qos(MqttQos.AT_LEAST_ONCE).payload(text.getBytes(StandardCharsets.UTF_8)).send());
    }

    private static void serve(Socket s, int receiveMaximum, boolean sessionPresent, ScheduledExecutorService acks) throws Exception {
        var in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
        var out = s.getOutputStream();
        while (true) {
            int header = in.readUnsignedByte(), length = 0, shift = 0, b;
            do {
                b = in.readUnsignedByte();
                length |= (b & 127) << shift;
                shift += 7;
            } while (b > 127);
            byte[] body = in.readNBytes(length);
            switch (header >> 4) {
                case 1 -> write(out, 0x20, 6, sessionPresent ? 1 : 0, 0, 3, 0x21, receiveMaximum >> 8, receiveMaximum & 255);
                case 3 -> {
                    int topic = (body[0] & 255) << 8 | body[1] & 255, id = 2 + topic;
                    int hi = body[id] & 255, lo = body[id + 1] & 255, properties = body[id + 2];
                    int from = id + 3 + properties;
                    received.add(new String(body, from, body.length - from, StandardCharsets.UTF_8));
                    if (acking) acks.schedule(() -> {
                        write(out, 0x40, 2, hi, lo);
                        return null;
                    }, 20, TimeUnit.MILLISECONDS);
                }
                case 12 -> write(out, 0xD0, 0);
                default -> { }
            }
        }
    }

    private static synchronized void write(OutputStream out, int... bytes) throws IOException {
        byte[] data = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) data[i] = (byte) bytes[i];
        out.write(data);
        out.flush();
    }

    interface Task {
        void run() throws Exception;
    }

    private static void daemon(Task task) {
        var thread = new Thread(() -> {
            try {
                task.run();
            } catch (Exception ignored) {
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    private static void await(java.util.function.BooleanSupplier done, int seconds) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!done.getAsBoolean() && System.nanoTime() < end) Thread.sleep(20);
    }
}
