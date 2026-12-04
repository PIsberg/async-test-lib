package com.example;

import java.io.*;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Four sockets send CONNECT with one client id at the same instant: each is owed a CONNACK or a close. */
public final class RawTakeover {
    public static void main(String[] args) throws Exception {
        try (Mq mq = Mq.start()) {
            int port = Integer.parseInt(mq.url.substring(mq.url.lastIndexOf(':') + 1));
            for (int sockets : new int[] {1, 4}) {
                AtomicInteger accepted = new AtomicInteger();
                AtomicInteger closed = new AtomicInteger();
                AtomicInteger silent = new AtomicInteger();
                int rounds = 100;
                ExecutorService pool = Executors.newFixedThreadPool(sockets);
                int silentRounds = 0;
                for (int r = 0; r < rounds; r++) {
                    String id = "t-" + sockets + "-" + r;
                    CyclicBarrier go = new CyclicBarrier(sockets);
                    List<Socket> open = new CopyOnWriteArrayList<>();
                    List<Future<?>> fs = new ArrayList<>();
                    int before = silent.get();
                    for (int i = 0; i < sockets; i++) {
                        fs.add(pool.submit(() -> {
                            Socket s = new Socket("127.0.0.1", port);
                            open.add(s);
                            ByteArrayOutputStream body = new ByteArrayOutputStream();
                            DataOutputStream d = new DataOutputStream(body);
                            d.writeUTF("MQTT");
                            d.writeByte(4);
                            d.writeByte(2); // clean session
                            d.writeShort(60);
                            d.writeUTF(id);
                            byte[] b = body.toByteArray();
                            go.await();
                            s.getOutputStream().write(0x10);
                            s.getOutputStream().write(b.length);
                            s.getOutputStream().write(b);
                            s.getOutputStream().flush();
                            s.setSoTimeout(5_000);
                            try {
                                int first = s.getInputStream().read();
                                if (first == 0x20) accepted.incrementAndGet();
                                else closed.incrementAndGet();
                            } catch (SocketTimeoutException e) {
                                silent.incrementAndGet();
                            } catch (IOException e) {
                                closed.incrementAndGet();
                            }
                            return null;
                        }));
                    }
                    for (Future<?> f : fs) f.get(60, TimeUnit.SECONDS);
                    for (Socket s : open) s.close();
                    if (silent.get() > before) silentRounds++;
                    if (silentRounds == 10) {
                        rounds = r + 1;
                        break;
                    }
                }
                pool.shutdown();
                System.out.println("CONNECT sockets=" + sockets + " rounds=" + rounds + " connack=" + accepted + " closed=" + closed
                        + " noAnswerIn5s=" + silent + " roundsWithSilence=" + silentRounds);
            }
        }
        System.exit(0);
    }
}
