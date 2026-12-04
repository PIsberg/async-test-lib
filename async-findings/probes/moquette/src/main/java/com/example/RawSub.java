package com.example;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A minimal MQTT 3.1.1 subscriber with a persistent session, written on a socket so that no client
 * library stands between the broker and the count. A message is recorded as soon as its PUBLISH is read,
 * and only then acknowledged: anything the broker sends and does not see acknowledged it still owes.
 */
public final class RawSub {
    final ConcurrentHashMap<String, Integer> count = new ConcurrentHashMap<>();
    /** Every PUBLISH read, in order: payload, packet id and whether the DUP flag was set. */
    final java.util.List<String> log = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** False: read publishes and acknowledge none of them. */
    volatile boolean acknowledge = true;
    private final int port;
    private final String id;
    private Socket socket;
    private Thread reader;
    private OutputStream out;

    RawSub(int port, String id) {
        this.port = port;
        this.id = id;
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
        d.writeUTF(id);
        send(0x10, b.toByteArray());
        Packet ack = read(in);
        if (ack.type() != 2 || ack.body[1] != 0) throw new IOException("not accepted");
        socket.setSoTimeout(0);
        reader = new Thread(() -> {
            try {
                while (true) handle(read(in));
            } catch (IOException closed) {
                // the connection was closed, by us or by the broker
            }
        });
        reader.start();
    }

    void subscribe(String topic, int qos) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(b);
        d.writeShort(1);
        d.writeUTF(topic);
        d.writeByte(qos);
        send(0x82, b.toByteArray());
    }

    void disconnect() throws IOException, InterruptedException {
        try {
            send(0xE0, new byte[0]);
        } finally {
            socket.close();
            reader.join();
        }
    }

    private void handle(Packet p) throws IOException {
        if (p.type() == 3) {
            int qos = (p.header >> 1) & 3;
            int topicLength = ((p.body[0] & 255) << 8) | (p.body[1] & 255);
            int at = 2 + topicLength;
            int packetId = 0;
            if (qos > 0) {
                packetId = ((p.body[at] & 255) << 8) | (p.body[at + 1] & 255);
                at += 2;
            }
            String body = new String(p.body, at, p.body.length - at, StandardCharsets.UTF_8);
            count.merge(body, 1, Integer::sum);
            log.add(body + "#" + packetId + ((p.header & 8) != 0 ? "dup" : ""));
            if (!acknowledge) return;
            if (qos == 1) reply(0x40, packetId);
            if (qos == 2) reply(0x50, packetId);
        } else if (p.type() == 6) {
            reply(0x70, ((p.body[0] & 255) << 8) | (p.body[1] & 255));
        }
    }

    private void reply(int header, int packetId) throws IOException {
        send(header, new byte[] {(byte) (packetId >> 8), (byte) packetId});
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
            if (digit < 128) break;
        }
        byte[] body = new byte[length];
        in.readFully(body);
        return new Packet(header, body);
    }
}
