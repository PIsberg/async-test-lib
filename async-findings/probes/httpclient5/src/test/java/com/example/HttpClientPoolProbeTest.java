package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Apache HttpClient 5 pooling manager (max 4) against a local JDK server: every reply is the caller's own, leases return to 0. */
class HttpClientPoolProbeTest {
    HttpServer server;
    PoolingHttpClientConnectionManager cm;
    CloseableHttpClient client;
    int port;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();
    final AtomicInteger maxLeased = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            byte[] b = ex.getRequestURI().getPath().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();
        port = server.getAddress().getPort();
        cm = new PoolingHttpClientConnectionManager();
        cm.setMaxTotal(4);
        cm.setDefaultMaxPerRoute(4);
        client = HttpClients.custom().setConnectionManager(cm).build();
    }

    @AfterEach
    void check() throws Exception {
        int leased = cm.getTotalStats().getLeased();
        int pending = cm.getTotalStats().getPending();
        client.close();
        server.stop(0);
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " errors=" + errors + " maxLeased=" + maxLeased + " leasedAtEnd=" + leased + " pending=" + pending);
        assertEquals(0, errors.get(), "request threw");
        assertEquals(0, wrong.get(), "a caller got another caller's body");
        assertTrue(maxLeased.get() <= 4, "more than 4 leased: " + maxLeased);
        assertEquals(0, leased, "connections still leased after every response was consumed");
        assertEquals(0, pending, "requests still pending");
    }

    @AsyncTest(threads = 6, invocations = 60, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            String got = client.execute(new HttpGet("http://127.0.0.1:" + port + "/r" + n), r -> EntityUtils.toString(r.getEntity()));
            if (!("/r" + n).equals(got)) wrong.incrementAndGet();
            maxLeased.accumulateAndGet(cm.getTotalStats().getLeased(), Math::max);
        } catch (Throwable e) {
            errors.incrementAndGet();
            System.out.println("PROBE error " + e);
        }
    }
}
