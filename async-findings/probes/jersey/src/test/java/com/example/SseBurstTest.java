package com.example;

import jakarta.ws.rs.client.*;
import jakarta.ws.rs.core.*;
import jakarta.ws.rs.sse.*;
import java.util.concurrent.atomic.*;
import org.glassfish.grizzly.http.server.HttpServer;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;

/** Four workers publish 100 events each through the shared SseBroadcaster to one healthy local client. */
class SseBurstTest {
    static HttpServer srv; static Client c; static WebTarget t; static SseEventSource src;
    static final AtomicInteger got = new AtomicInteger(), closed = new AtomicInteger(), reconnects = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        srv = Srv.start(18091); c = ClientBuilder.newClient(); t = c.target("http://127.0.0.1:18091");
        src = SseEventSource.target(t.path("sse")).build();
        src.register(e -> got.incrementAndGet(), th -> {}, closed::incrementAndGet);
        src.open();
        long dl = System.currentTimeMillis() + 10000; while (Srv.sinks.get() < 1 && System.currentTimeMillis() < dl) Thread.sleep(10);
    }

    @AsyncTest(threads = 4, invocations = 1, detectAll = true, timeoutMs = 60_000, useVirtualThreads = false)
    void publish() {
        try (var r = t.path("pub/100").request().post(Entity.text("w"))) { r.readEntity(String.class); }
    }

    @AfterAll
    static void report() throws Exception {
        Thread.sleep(3000);
        System.out.println("RESULT sse expected=400 received=" + got + " sinks(connections)=" + Srv.sinks + " closedCallbacks=" + closed);
        src.close(); c.close(); srv.shutdownNow();
    }
}
