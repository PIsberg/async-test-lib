package com.example;

import jakarta.inject.Singleton;
import jakarta.ws.rs.*;
import jakarta.ws.rs.container.*;
import jakarta.ws.rs.core.*;
import jakarta.ws.rs.sse.*;
import java.net.URI;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.glassfish.grizzly.http.server.HttpServer;
import org.glassfish.jersey.grizzly2.httpserver.GrizzlyHttpServerFactory;
import org.glassfish.jersey.server.ResourceConfig;

/** Embedded Jersey on Grizzly with a few resources used by the probes. */
public final class Srv {
    public static final AtomicLong resumedTrue = new AtomicLong(), resumedFalse = new AtomicLong();
    public static final ScheduledExecutorService TIMER = Executors.newScheduledThreadPool(4);
    public static volatile Sse sse; public static volatile SseBroadcaster bc;
    public static final AtomicInteger sinks = new AtomicInteger();
    public static final ConcurrentHashMap<String, Boolean> resumeResult = new ConcurrentHashMap<>();

    @Path("/") @Singleton
    public static class Res {
        private final AtomicInteger perSingleton = new AtomicInteger();
        @GET @Path("echo/{x}") public String echo(@PathParam("x") String x) { perSingleton.incrementAndGet(); return x; }

        @GET @Path("async/{n}")
        public void async(@PathParam("n") String n, @Suspended AsyncResponse ar, @QueryParam("d") @DefaultValue("20") long d) {
            ar.setTimeout(20, TimeUnit.MILLISECONDS);
            ar.setTimeoutHandler(r -> r.resume(Response.status(503).entity("timeout:" + n).build()));
            TIMER.schedule(() -> {
                boolean b = ar.resume("ok:" + n);
                resumeResult.put(n, b);
                (b ? resumedTrue : resumedFalse).incrementAndGet();
            }, d, TimeUnit.MILLISECONDS);
        }

        @GET @Path("sse") @Produces(MediaType.SERVER_SENT_EVENTS)
        public void sse(@Context SseEventSink sink, @Context Sse s) {
            synchronized (Srv.class) { if (bc == null) { sse = s; bc = s.newBroadcaster(); } }
            bc.register(sink); sinks.incrementAndGet();
        }
        @POST @Path("pub/{n}") public String pub(@PathParam("n") int n, String tag) {
            for (int i = 0; i < n; i++) bc.broadcast(sse.newEvent(tag + ":" + i));
            return "done";
        }
        @POST @Path("bclose") public String close() { bc.close(); return "closed"; }
    }

    public static HttpServer start(int port) {
        return GrizzlyHttpServerFactory.createHttpServer(URI.create("http://127.0.0.1:" + port + "/"), new ResourceConfig(Res.class));
    }
}
