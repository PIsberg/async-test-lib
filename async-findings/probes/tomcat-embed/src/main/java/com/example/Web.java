package com.example;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;

/** Embedded Tomcat; clients hit /own (per-session value), /shared (one session, distinct attribute per call) and /async (startAsync completed from another thread). */
public final class Web {
    static final ScheduledExecutorService completer = Executors.newScheduledThreadPool(4);

    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), per = Integer.getInteger("per", 200);
        var tomcat = new Tomcat(); tomcat.setBaseDir(Files.createTempDirectory("tc").toString()); tomcat.setPort(0); tomcat.getConnector();
        Context ctx = tomcat.addContext("", Files.createTempDirectory("tcd").toString());
        Tomcat.addServlet(ctx, "own", new HttpServlet() { protected void doGet(HttpServletRequest rq, HttpServletResponse rs) throws IOException {
            var s = rq.getSession(true); var mine = rq.getParameter("id");
            var prev = (String) s.getAttribute("v"); if (prev == null) s.setAttribute("v", mine);
            rs.getWriter().print((prev == null ? mine : prev) + "|" + s.getId()); } }).setAsyncSupported(true);
        ctx.addServletMappingDecoded("/own", "own");
        Tomcat.addServlet(ctx, "shared", new HttpServlet() { protected void doGet(HttpServletRequest rq, HttpServletResponse rs) throws IOException {
            var s = rq.getSession(true); s.setAttribute("a" + rq.getParameter("i"), "x");
            int n = 0; for (var e = s.getAttributeNames(); e.hasMoreElements(); e.nextElement()) n++;
            rs.getWriter().print(n); } });
        ctx.addServletMappingDecoded("/shared", "shared");
        Tomcat.addServlet(ctx, "async", new HttpServlet() { protected void doGet(HttpServletRequest rq, HttpServletResponse rs) {
            var ac = rq.startAsync(); var id = rq.getParameter("i"); ac.setTimeout(10000);
            completer.schedule(() -> { try { ac.getResponse().getWriter().print("r" + id); } catch (IOException ignore) { } ac.complete(); }, ThreadLocalRandom.current().nextInt(3), TimeUnit.MILLISECONDS); } }).setAsyncSupported(true);
        ctx.addServletMappingDecoded("/async", "async");
        tomcat.start(); int port = tomcat.getConnector().getLocalPort();
        var errors = new ConcurrentHashMap<String, LongAdder>();
        var ownOk = new LongAdder(); var ownBad = new LongAdder(); var asyncOk = new LongAdder(); var asyncBad = new LongAdder(); var sharedMax = new AtomicInteger(); var sharedCalls = new LongAdder();
        var pool = Executors.newFixedThreadPool(threads); var done = new CountDownLatch(threads);
        var cm = new CookieManager();
        var sharedClient = HttpClient.newBuilder().cookieHandler(cm).build();
        // seed the shared session
        sharedClient.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/shared?i=seed")).build(), HttpResponse.BodyHandlers.ofString());
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.execute(() -> {
                try {
                    var own = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
                    var plain = HttpClient.newHttpClient();
                    for (int i = 0; i < per; i++) {
                        try {
                            var r = own.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/own?id=c" + id)).build(), HttpResponse.BodyHandlers.ofString()).body();
                            if (r.startsWith("c" + id + "|")) ownOk.increment(); else ownBad.increment();
                            sharedClient.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/shared?i=" + id + "_" + i)).build(), HttpResponse.BodyHandlers.ofString());
                            sharedCalls.increment();
                            var a = plain.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/async?i=" + id + "_" + i)).build(), HttpResponse.BodyHandlers.ofString()).body();
                            if (a.equals("r" + id + "_" + i)) asyncOk.increment(); else asyncBad.increment();
                        } catch (Throwable e) { errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment(); }
                    }
                } finally { done.countDown(); }
            });
        }
        done.await(300, TimeUnit.SECONDS);
        var fin = sharedClient.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/shared?i=final")).build(), HttpResponse.BodyHandlers.ofString()).body();
        var err = new TreeMap<String, Long>(); errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT " + threads + " clients x " + per + ": own-session value right " + ownOk + " wrong " + ownBad + "; async right " + asyncOk + " wrong " + asyncBad + "; shared session attributes after " + sharedCalls + " calls: " + fin + " (expected " + (sharedCalls.sum() + 2) + "); errors " + err);
        tomcat.stop(); System.exit(0);
    }
}
