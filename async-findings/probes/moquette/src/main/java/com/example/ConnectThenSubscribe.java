package com.example;

import java.io.*;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicInteger;

/** Connect, wait for CONNACK, subscribe at once, and see whether a SUBACK comes back. */
public final class ConnectThenSubscribe {
    public static void main(String[] args) throws Exception {
        try (Mq mq = Mq.start()) {
            int port = Integer.parseInt(mq.url.substring(mq.url.lastIndexOf(':') + 1));
            for (int threads : new int[] {1, 8}) {
                AtomicInteger subacked = new AtomicInteger();
                AtomicInteger closed = new AtomicInteger();
                Plain.parallel(threads, t -> {
                    for (int i = 0; i < 2_000 / threads; i++) {
                        try (Socket s = new Socket("127.0.0.1", port)) {
                            s.setSoTimeout(10_000);
                            DataInputStream in = new DataInputStream(s.getInputStream());
                            String id = "s-" + threads + "-" + t + "-" + i;
                            ByteArrayOutputStream b = new ByteArrayOutputStream();
                            DataOutputStream d = new DataOutputStream(b);
                            d.writeUTF("MQTT");
                            d.writeByte(4);
                            d.writeByte(2);
                            d.writeShort(60);
                            d.writeUTF(id);
                            send(s, 0x10, b.toByteArray());
                            byte[] connack = new byte[4];
                            in.readFully(connack);
                            b.reset();
                            d.writeShort(1);
                            d.writeUTF("t/" + id);
                            d.writeByte(1);
                            send(s, 0x82, b.toByteArray());
                            if (in.read() == 0x90) subacked.incrementAndGet();
                            else closed.incrementAndGet();
                        } catch (IOException e) {
                            closed.incrementAndGet();
                        }
                    }
                });
                System.out.println("SUBSCRIBE-AFTER-CONNACK threads=" + threads + " attempts=" + (subacked.get() + closed.get())
                        + " suback=" + subacked + " connectionClosedInstead=" + closed);
            }
        }
        System.exit(0);
    }

    static void send(Socket s, int header, byte[] body) throws IOException {
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        packet.write(header);
        packet.write(body.length);
        packet.write(body);
        s.getOutputStream().write(packet.toByteArray());
        s.getOutputStream().flush();
    }
}
