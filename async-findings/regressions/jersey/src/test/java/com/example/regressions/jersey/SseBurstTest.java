package com.example.regressions.jersey;

// caught-by #2029: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseBroadcaster;
import jakarta.ws.rs.sse.SseEventSink;
import jakarta.ws.rs.sse.SseEventSource;
import org.glassfish.grizzly.http.server.HttpServer;
import org.glassfish.jersey.grizzly2.httpserver.GrizzlyHttpServerFactory;
import org.glassfish.jersey.server.ResourceConfig;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.jersey.Runs.causeChain;
import static com.example.regressions.jersey.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Eclipse Jersey 4.0.3 {@code jersey-media-sse}: {@code SseBroadcaster} closes the sink of a healthy,
 * connected client and drops the events it had buffered once the publishers get more than 256
 * events ahead of the thread writing to the socket (async-findings report 148, #2029).
 * {@code JerseySseBroadcaster} offers each event with the {@code BEST_EFFORT} strategy of
 * {@code SubmissionPublisher}; a full 256-item subscriber buffer calls {@code onDrop}, which closes
 * the sink and cancels the subscription, while {@code broadcast()} returns a completed future. The
 * report saw one client receive 1 of 400 events from 4 publishers x 100, and 0 of 300 from one.
 *
 * <p>The invariant: every event broadcast to a connected client that keeps reading reaches it. An
 * embedded Grizzly server on a loopback port takes one {@code SseEventSource} connection; each round
 * 4 workers broadcast {@value #EVENTS} events each, then one worker waits until the client has
 * received them all or has received nothing new for 3 s. The twin sends the same events through the
 * documented {@code SseEventSink.send}, one at a time under a lock and waiting for each send, and the
 * client receives every one.
 */
class SseBurstTest {

    private static final int THREADS = 4;
    private static final int EVENTS = 250;
    private static final long QUIET_MS = 3_000;

    /** The server side of the one stream, shared with the resource below. */
    static final class Hub {
        volatile Sse sse;
        volatile SseBroadcaster broadcaster;
        volatile SseEventSink sink;
        volatile SseEventSink first;
        final AtomicInteger connections = new AtomicInteger();
    }

    static volatile Hub hub;

    @Path("events")
    public static class Events {
        @GET
        @Produces(MediaType.SERVER_SENT_EVENTS)
        public void open(@Context SseEventSink sink, @Context Sse sse) {
            Hub h = hub;
            synchronized (h) {
                if (h.broadcaster == null) {
                    h.sse = sse;
                    h.broadcaster = sse.newBroadcaster();
                }
                h.broadcaster.register(sink);
                h.sink = sink;
                if (h.first == null) {
                    h.first = sink;
                }
                h.connections.incrementAndGet();
            }
        }
    }

    private static int run(boolean viaSink, int rounds) throws Throwable {
        Hub h = new Hub();
        hub = h;
        HttpServer server = GrizzlyHttpServerFactory.createHttpServer(URI.create("http://127.0.0.1:0/"), new ResourceConfig(Events.class));
        Client client = ClientBuilder.newClient();
        AtomicInteger received = new AtomicInteger();
        try {
            int port = server.getListeners().iterator().next().getPort();
            SseEventSource source = SseEventSource.target(client.target("http://127.0.0.1:" + port + "/events")).build();
            source.register(event -> received.incrementAndGet());
            source.open();
            try {
                long deadline = System.currentTimeMillis() + 10_000;
                while (h.connections.get() < 1) {
                    if (System.currentTimeMillis() > deadline) {
                        throw new IllegalStateException("the client never connected");
                    }
                    Thread.sleep(10);
                }
                AtomicInteger bodies = new AtomicInteger();
                Object lock = new Object();
                Usefulness.run(config(THREADS, rounds).build(), () -> {
                    int body = bodies.getAndIncrement();
                    int round = body / THREADS;
                    for (int i = 0; i < EVENTS; i++) {
                        String data = "r" + round + "-w" + body % THREADS + "-" + i;
                        if (viaSink) {
                            synchronized (lock) {
                                h.sink.send(h.sse.newEvent(data)).toCompletableFuture().join();
                            }
                        } else {
                            h.broadcaster.broadcast(h.sse.newEvent(data));
                        }
                    }
                    Usefulness.meet();
                    if (body % THREADS == 0) {
                        int sent = (round + 1) * THREADS * EVENTS;
                        awaitQuiet(received, sent);
                        if (received.get() != sent) {
                            throw new AssertionError("round " + round + ": " + sent + " events were broadcast to one connected client and it received "
                                    + received.get() + "; the server closed its first sink: " + h.first.isClosed()
                                    + ", connections opened: " + h.connections.get());
                        }
                    }
                });
            } finally {
                source.close();
            }
        } finally {
            client.close();
            server.shutdownNow();
        }
        return received.get();
    }

    /** Waits until {@code expected} events arrived or none arrived for {@link #QUIET_MS}. */
    private static void awaitQuiet(AtomicInteger received, int expected) throws InterruptedException {
        int last = -1;
        long quietSince = System.currentTimeMillis();
        while (received.get() < expected) {
            int now = received.get();
            if (now != last) {
                last = now;
                quietSince = System.currentTimeMillis();
            } else if (System.currentTimeMillis() - quietSince > QUIET_MS) {
                return;
            }
            Thread.sleep(20);
        }
    }

    @Test
    @Tag("async-finding-2029")
    void aBurstOfBroadcastsClosesAHealthyClientsSinkAndDropsItsEvents() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false, 5));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("events were broadcast to one connected client and it received"), chain);
    }

    @Test
    void theSameEventsSentThroughTheSinkAllArrive() throws Throwable {
        int rounds = 3;
        assertEquals(rounds * THREADS * EVENTS, run(true, rounds));
    }
}
