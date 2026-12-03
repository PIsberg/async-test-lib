package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.java_websocket.WebSocket;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.handshake.ServerHandshake;
import org.java_websocket.server.WebSocketServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Many threads send on shared client connections; the server echoes to the sender. Every message
 * comes back intact, exactly once, on the connection that sent it.
 */
class WebSocketProbeTest {
    static final int CLIENTS = 3;
    static WebSocketServer server;
    static final Client[] clients = new Client[CLIENTS];
    static final Map<String, AtomicInteger> echoes = new ConcurrentHashMap<>();
    static final AtomicInteger foreign = new AtomicInteger();
    static final AtomicInteger corrupt = new AtomicInteger();
    static final AtomicInteger socketErrors = new AtomicInteger();

    static final class Client extends WebSocketClient {
        final int id;

        Client(URI uri, int id) {
            super(uri);
            this.id = id;
        }

        @Override public void onOpen(ServerHandshake h) { }
        @Override public void onMessage(String message) { received(id, message); }
        @Override public void onMessage(ByteBuffer bytes) {
            byte[] b = new byte[bytes.remaining()];
            bytes.get(b);
            received(id, new String(b));
        }
        @Override public void onClose(int code, String reason, boolean remote) { }
        @Override public void onError(Exception ex) {
            if (socketErrors.incrementAndGet() < 4) ex.printStackTrace(System.out);
        }
    }

    static void received(int client, String message) {
        String[] p = message.split("\\|", 3);
        if (p.length != 3 || !p[2].equals(payload(p[1]))) {
            corrupt.incrementAndGet();
            return;
        }
        if (Integer.parseInt(p[0]) != client) foreign.incrementAndGet();
        echoes.computeIfAbsent(p[1], k -> new AtomicInteger()).incrementAndGet();
    }

    static String payload(String key) {
        int n = Math.abs(key.hashCode());
        return key.repeat(1 + (n % 7) * (n % 11 == 0 ? 400 : 12));
    }

    @BeforeAll
    static void start() throws Exception {
        CountDownLatch up = new CountDownLatch(1);
        server = new WebSocketServer(new InetSocketAddress("127.0.0.1", 0), 4) {
            @Override public void onOpen(WebSocket conn, ClientHandshake handshake) { }
            @Override public void onClose(WebSocket conn, int code, String reason, boolean remote) { }
            @Override public void onMessage(WebSocket conn, String message) { conn.send(message); }
            @Override public void onMessage(WebSocket conn, ByteBuffer message) { conn.send(message); }
            @Override public void onError(WebSocket conn, Exception ex) {
                if (socketErrors.incrementAndGet() < 4) ex.printStackTrace(System.out);
            }
            @Override public void onStart() { up.countDown(); }
        };
        server.start();
        up.await(10, TimeUnit.SECONDS);
        for (int i = 0; i < CLIENTS; i++) {
            clients[i] = new Client(new URI("ws://127.0.0.1:" + server.getPort()), i);
            clients[i].connectBlocking(10, TimeUnit.SECONDS);
        }
    }

    @AfterAll
    static void stop() throws Exception {
        for (Client c : clients) c.closeBlocking();
        server.stop(2000);
    }

    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger sent = new AtomicInteger();

    @AfterEach
    void check() throws Exception {
        long deadline = System.currentTimeMillis() + 60_000;
        while (echoes.size() < sent.get() && System.currentTimeMillis() < deadline) Thread.sleep(100);
        Thread.sleep(500);
        long dup = echoes.values().stream().filter(v -> v.get() > 1).count();
        System.out.println("PROBE bodies=" + bodies + " sent=" + sent + " echoed=" + echoes.size() + " duplicated=" + dup
                + " corrupt=" + corrupt + " onWrongConnection=" + foreign + " socketErrors=" + socketErrors);
        assertEquals(0, corrupt.get(), "a message arrived damaged");
        assertEquals(0, foreign.get(), "a message arrived on another connection");
        assertEquals(sent.get(), echoes.size(), "a message was lost");
        assertEquals(0, dup, "a message arrived twice");
    }

    @AsyncTest(threads = 8, invocations = 60, detectAll = true, timeoutMs = 600_000)
    void body() {
        int n = bodies.getAndIncrement();
        for (int i = 0; i < 10; i++) {
            int c = (n + i) % CLIENTS;
            String key = "m" + n + "-" + i;
            String message = c + "|" + key + "|" + payload(key);
            if (i % 2 == 0) clients[c].send(message);
            else clients[c].send(message.getBytes());
            sent.incrementAndGet();
        }
    }
}
