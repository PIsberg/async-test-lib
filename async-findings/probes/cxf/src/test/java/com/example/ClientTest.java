package com.example;

import jakarta.ws.rs.client.*;
import jakarta.ws.rs.client.Client;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.apache.cxf.jaxrs.client.*;
import se.deversity.asynctest.AsyncTest;

/** Shared JAX-RS Client, shared thread-safe proxy, shared WebClient and async calls against one embedded CXF server. */
class ClientTest {
    static Srv srv; static Client client; static WebTarget target; static Srv.Api proxy; static Srv.Api tsProxy; static WebClient web;
    static final AtomicInteger seq = new AtomicInteger();
    static final AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong();
    static volatile String firstFailure;

    static void check(String want, String got) { if (("ok:" + want).equals(got)) ok.incrementAndGet(); else { wrong.incrementAndGet(); if (firstFailure == null) firstFailure = want + " got " + got; } }
    static void fail(Throwable t) {
        failed.incrementAndGet();
        if (firstFailure == null) { var sw = new java.io.StringWriter(); t.printStackTrace(new java.io.PrintWriter(sw)); firstFailure = Thread.currentThread().getName() + " " + sw; }
    }

    @BeforeAll static void start() {
        srv = new Srv();
        client = ClientBuilder.newClient(); target = client.target(srv.url);
        proxy = JAXRSClientFactory.create(srv.url, Srv.Api.class);
        tsProxy = JAXRSClientFactory.create(srv.url, Srv.Api.class, java.util.List.of(), true);
        web = WebClient.create(srv.url, java.util.List.of(), true);
    }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 200_000, useVirtualThreads = false)
    void jaxrsClientShared() {
        var id = "c" + seq.getAndIncrement();
        try { check(id, target.path("r/echo").path(id).request().get(String.class)); } catch (Throwable t) { fail(t); }
    }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 200_000, useVirtualThreads = false)
    void threadSafeProxy() {
        var id = "p" + seq.getAndIncrement();
        try { check(id, tsProxy.echo(id)); } catch (Throwable t) { fail(t); }
    }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 200_000, useVirtualThreads = false)
    void threadSafeProxyHeader() {
        var id = "h" + seq.getAndIncrement();
        try { WebClient.client(tsProxy).reset().header("X-Id", id); check(id, tsProxy.hdr(null)); } catch (Throwable t) { fail(t); }
    }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 200_000, useVirtualThreads = false)
    void threadSafeWebClient() {
        var id = "w" + seq.getAndIncrement();
        try { check(id, web.replacePath("/r/echo/" + id).accept("text/plain").get(String.class)); } catch (Throwable t) { fail(t); }
    }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 200_000, useVirtualThreads = false)
    void asyncClient() throws Exception {
        var id = "a" + seq.getAndIncrement();
        try {
            var f = target.path("r/echo").path(id).request().async().get(String.class);
            check(id, f.get(30, TimeUnit.SECONDS));
        } catch (Throwable t) { fail(t); }
    }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 200_000, useVirtualThreads = false)
    void postShared() {
        var id = "b" + seq.getAndIncrement();
        try { check(id, target.path("r/post").request().post(Entity.text(id), String.class)); } catch (Throwable t) { fail(t); }
    }

    @AfterAll static void report() { client.close(); srv.stop(); System.out.println("RESULT right=" + ok + " wrong=" + wrong + " failed=" + failed + " first=" + firstFailure); }
}
