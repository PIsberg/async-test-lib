package com.example.regressions.moquette;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A minimal MQTT 3.1.1 subscriber with a persistent session (clean session off), written on a
 * socket so that no client library resends, acknowledges or reorders anything between the broker
 * and the log. A PUBLISH is logged as soon as it is read, and only then acknowledged, if
 * {@link #acknowledge} is set: a publish it reads and does not acknowledge the broker still owes it.
 */
final class RawSubscriber {

    /** Every PUBLISH read on the current connection, in order, as payload#packetId. */
    final List<String> log = new CopyOnWriteArrayList<>();
    /** False: read publishes and acknowledge none of them. */
    volatile boolean acknowledge = true;
    private final int port;
    private final String clientId;
    private Socket socket;
    private Thread reader;
    private OutputStream out;
    private volatile CountDownLatch subAck = new CountDownLatch(1);

    RawSubscriber(int port, String clientId) {
        this.port = port;
        this.clientId = clientId;
    }

    void connect() throws IOException {
        socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(30_000);
        out = socket.getOutputStream();
        DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(b);
        d.writeUTF("MQTT");
        d.writeByte(4);
        d.writeByte(0); // clean session off
        d.writeShort(60);
        d.writeUTF(clientId);
        send(0x10, b.toByteArray());
        Packet ack = read(in);
        if (ack.type() != 2 || ack.body[1] != 0) {
            throw new IOException("CONNECT of " + clientId + " not accepted");
        }
        socket.setSoTimeout(0);
        reader = new Thread(() -> {
            try {
                while (true) {
                    handle(read(in));
                }
            } catch (IOException closed) {
                // the connection was closed, by us or by the broker
            }
        }, "raw-subscriber-" + clientId);
        reader.setDaemon(true);
        reader.start();
    }

    /**
     * Connects and subscribes at QoS 1, returning once the broker has answered with SUBACK. A
     * SUBSCRIBE sent right after CONNACK can lose its connection on 0.17 (report 77, finding 3:
     * 4 of 4000 connections), which is a different defect from the one under test, so a
     * subscription that gets no SUBACK is tried again on a new connection, up to three times.
     * Nothing has been published to the topic yet, so a retry changes nothing the test reads.
     */
    void connectAndSubscribe(String topic) throws IOException, InterruptedException {
        for (int attempt = 1; ; attempt++) {
            connect();
            try {
                subscribe(topic);
                return;
            } catch (IOException noSubAck) {
                socket.close();
                reader.join();
                if (attempt == 3) {
                    throw noSubAck;
                }
            }
        }
    }

    private void subscribe(String topic) throws IOException, InterruptedException {
        subAck = new CountDownLatch(1);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(b);
        d.writeShort(1);
        d.writeUTF(topic);
        d.writeByte(1);
        send(0x82, b.toByteArray());
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!subAck.await(100, TimeUnit.MILLISECONDS)) {
            if (!reader.isAlive()) {
                throw new IOException("the broker closed the connection of " + clientId + " before SUBACK");
            }
            if (System.nanoTime() - end > 0) {
                throw new IOException("no SUBACK for " + clientId + " in 10 s");
            }
        }
    }

    void disconnect() throws IOException, InterruptedException {
        if (socket == null) {
            return; // never connected
        }
        try {
            send(0xE0, new byte[0]);
        } finally {
            socket.close();
            reader.join();
        }
    }

    /** True once a publish whose payload is {@code body} has been read on this connection, waiting at most {@code millis}. */
    boolean awaitPayload(String body, long millis) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (!seen(body)) {
            if (System.nanoTime() - end > 0) {
                return false;
            }
            Thread.sleep(20);
        }
        return true;
    }

    boolean seen(String body) {
        return log.stream().anyMatch(s -> s.startsWith(body + "#"));
    }

    private void handle(Packet p) throws IOException {
        if (p.type() == 9) {
            subAck.countDown();
        } else if (p.type() == 3) {
            int qos = (p.header >> 1) & 3;
            int topicLength = ((p.body[0] & 255) << 8) | (p.body[1] & 255);
            int at = 2 + topicLength;
            int packetId = 0;
            if (qos > 0) {
                packetId = ((p.body[at] & 255) << 8) | (p.body[at + 1] & 255);
                at += 2;
            }
            log.add(new String(p.body, at, p.body.length - at, StandardCharsets.UTF_8) + "#" + packetId);
            if (acknowledge && qos == 1) {
                send(0x40, new byte[] {(byte) (packetId >> 8), (byte) packetId});
            }
        }
    }

    private synchronized void send(int header, byte[] body) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(header);
        int length = body.length;
        do {
            int digit = length % 128;
            length /= 128;
            b.write(length > 0 ? digit | 128 : digit);
        } while (length > 0);
        b.write(body);
        out.write(b.toByteArray());
        out.flush();
    }

    private record Packet(int header, byte[] body) {
        int type() {
            return header >> 4;
        }
    }

    private static Packet read(DataInputStream in) throws IOException {
        int header = in.readUnsignedByte();
        int length = 0;
        for (int shift = 0; ; shift += 7) {
            int digit = in.readUnsignedByte();
            length |= (digit & 127) << shift;
            if (digit < 128) {
                break;
            }
        }
        byte[] body = new byte[length];
        in.readFully(body);
        return new Packet(header, body);
    }
}
