package com.example;

import jakarta.ws.rs.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.cxf.jaxrs.JAXRSServerFactoryBean;
import org.apache.cxf.jaxrs.lifecycle.SingletonResourceProvider;
import org.apache.cxf.endpoint.Server;

/** Embedded CXF JAX-RS server on Jetty, ephemeral port. */
public final class Srv {
    public static final AtomicInteger hits = new AtomicInteger();

    @Path("/r")
    public interface Api {
        @GET @Path("echo/{id}") @Produces("text/plain") String echo(@PathParam("id") String id);
        @GET @Path("hdr") @Produces("text/plain") String hdr(@HeaderParam("X-Id") String id);
        @POST @Path("post") @Consumes("text/plain") @Produces("text/plain") String post(String body);
        @GET @Path("slow/{id}") @Produces("text/plain") String slow(@PathParam("id") String id);
    }

    public static class Res implements Api {
        public String echo(String id) { hits.incrementAndGet(); return "ok:" + id; }
        public String hdr(String id) { return "ok:" + id; }
        public String post(String body) { return "ok:" + body; }
        public String slow(String id) { try { Thread.sleep(2); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } return "ok:" + id; }
    }

    public final Server server; public final String url;

    public Srv() {
        var f = new JAXRSServerFactoryBean();
        f.setResourceClasses(Res.class);
        f.setResourceProvider(Res.class, new SingletonResourceProvider(new Res()));
        int port; try (var s = new java.net.ServerSocket(0)) { port = s.getLocalPort(); } catch (java.io.IOException e) { throw new RuntimeException(e); }
        f.setAddress("http://127.0.0.1:" + port + "/app");
        server = f.create();
        url = server.getEndpoint().getEndpointInfo().getAddress();
    }

    public void stop() { server.stop(); server.destroy(); }
}
