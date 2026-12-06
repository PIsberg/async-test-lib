package com.example;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers hit one embedded Tomcat: a request on a shared session sets a distinct attribute; the final count is compared. */
class WebTest {
    static Tomcat tomcat; static int port; static HttpClient client;
    static final AtomicInteger seq = new AtomicInteger();
    static final AtomicLong sent = new AtomicLong(), failed = new AtomicLong();

    @BeforeAll
    static void start() throws Exception {
        tomcat = new Tomcat(); tomcat.setBaseDir(Files.createTempDirectory("tct").toString()); tomcat.setPort(0); tomcat.getConnector();
        var ctx = tomcat.addContext("", Files.createTempDirectory("tctd").toString());
        Tomcat.addServlet(ctx, "s", new HttpServlet() { protected void doGet(HttpServletRequest rq, HttpServletResponse rs) throws java.io.IOException {
            var s = rq.getSession(true); s.setAttribute("a" + rq.getParameter("i"), "x");
            int n = 0; for (var e = s.getAttributeNames(); e.hasMoreElements(); e.nextElement()) n++;
            rs.getWriter().print(n); } });
        ctx.addServletMappingDecoded("/s", "s");
        tomcat.start(); port = tomcat.getConnector().getLocalPort();
        client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/s?i=seed")).build(), HttpResponse.BodyHandlers.ofString());
    }

    @AsyncTest(threads = 8, invocations = 400, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void request() {
        try {
            client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/s?i=" + seq.getAndIncrement())).build(), HttpResponse.BodyHandlers.ofString());
            sent.incrementAndGet();
        } catch (Exception e) { failed.incrementAndGet(); }
    }

    @AfterAll
    static void report() throws Exception {
        var n = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/s?i=final")).build(), HttpResponse.BodyHandlers.ofString()).body();
        System.out.println("RESULT sent=" + sent + " failed=" + failed + " attributes=" + n + " expected=" + (sent.get() + 2));
        tomcat.stop();
    }
}
