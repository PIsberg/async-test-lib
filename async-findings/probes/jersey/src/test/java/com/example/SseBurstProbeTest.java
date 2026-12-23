package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.sse.SseEventSource;
import java.util.concurrent.atomic.AtomicInteger;
import org.glassfish.grizzly.http.server.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * One healthy local SSE client listens on a resource that registers its sink with one shared SseBroadcaster. Four
 * threads at once each post a request that broadcasts 100 events. The client must receive all 400 on its one
 * connection. Fails on 4.0.3.
 */
class SseBurstProbeTest {
    static HttpServer server;
    static Client client;
    static SseEventSource source;
    static WebTarget target;
    static final AtomicInteger received = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        server = Srv.start(18092);
        client = ClientBuilder.newClient();
        target = client.target("http://127.0.0.1:18092");
        source = SseEventSource.target(target.path("sse")).build();
        source.register(event -> received.incrementAndGet());
        source.open();
        long deadline = System.currentTimeMillis() + 10_000;
        while (Srv.sinks.get() < 1 && System.currentTimeMillis() < deadline) Thread.sleep(10);
    }

    @AsyncTest(threads = 4, invocations = 1, timeoutMs = 60_000, useVirtualThreads = false)
    void publishABurst() {
        try (var response = target.path("pub/100").request().post(Entity.text("w"))) {
            response.readEntity(String.class);
        }
    }

    @AfterAll
    static void verify() throws Exception {
        Thread.sleep(3000);
        int sinks = Srv.sinks.get();
        System.out.println("RESULT events broadcast=400 received=" + received + " connections the server saw=" + sinks);
        source.close();
        client.close();
        server.shutdownNow();
        assertEquals("400 received on 1 connection", received + " received on " + sinks + " connection" + (sinks == 1 ? "" : "s"));
    }
}
