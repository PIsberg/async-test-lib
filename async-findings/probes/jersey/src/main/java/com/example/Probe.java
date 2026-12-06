package com.example;

import jakarta.ws.rs.client.*;
import jakarta.ws.rs.core.*;
import jakarta.ws.rs.sse.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Agent-free scenarios: java -Dmode=async|echo|cold|sse com.example.Probe */
public final class Probe {
    static final int PORT = Integer.getInteger("port", 18090);
    public static void main(String[] a) throws Exception {
        String mode = System.getProperty("mode", "echo");
        int threads = Integer.getInteger("threads", 16), per = Integer.getInteger("per", 200);
        var srv = Srv.start(PORT);
        try {
            switch (mode) {
                case "echo" -> echo(threads, per);
                case "cold" -> cold(threads);
                case "async" -> async(threads, per);
                case "sse" -> sse(Integer.getInteger("clients", 4), threads, per);
                default -> throw new IllegalArgumentException(mode);
            }
        } finally { srv.shutdownNow(); Srv.TIMER.shutdownNow(); }
    }

    static void run(int threads, ThrowingIntConsumer body) throws Exception {
        var ex = Executors.newFixedThreadPool(threads); var go = new CyclicBarrier(threads); var fs = new ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) { int id = t; fs.add(ex.submit(() -> { go.await(); body.accept(id); return null; })); }
        for (var f : fs) f.get(120, TimeUnit.SECONDS);
        ex.shutdown();
    }
    interface ThrowingIntConsumer { void accept(int i) throws Exception; }

    /** Shared Client and WebTarget used by all threads. */
    static void echo(int threads, int per) throws Exception {
        var c = ClientBuilder.newClient(); var base = c.target("http://127.0.0.1:" + PORT + "/echo");
        var ok = new AtomicLong(); var bad = new AtomicLong(); var err = new AtomicLong();
        run(threads, id -> { for (int i = 0; i < per; i++) { String x = id + "-" + i;
            try { String r = base.path(x).request().get(String.class); if (x.equals(r)) ok.incrementAndGet(); else bad.incrementAndGet(); } catch (Exception e) { err.incrementAndGet(); } } });
        c.close();
        System.out.println("RESULT echo ok=" + ok + " wrong=" + bad + " failed=" + err);
    }

    /** First request from many threads right after start: ServiceLocator, resource model, first use. */
    static void cold(int threads) throws Exception {
        var ok = new AtomicLong(); var err = new AtomicLong(); var first = new ConcurrentLinkedQueue<String>();
        run(threads, id -> { var c = ClientBuilder.newClient();
            try { String r = c.target("http://127.0.0.1:" + PORT + "/echo/" + id).request().get(String.class);
                if (("" + id).equals(r)) ok.incrementAndGet(); else err.incrementAndGet(); } catch (Exception e) { err.incrementAndGet(); first.add(String.valueOf(e)); } finally { c.close(); } });
        System.out.println("RESULT cold ok=" + ok + " failed=" + err + " " + first.stream().limit(3).toList());
    }

    /** resume() racing the timeout: resume()==true must mean the client sees ok, ==false must mean timeout. */
    static void async(int threads, int per) throws Exception {
        var c = ClientBuilder.newClient(); var base = c.target("http://127.0.0.1:" + PORT + "/async");
        var okC = new AtomicLong(); var toC = new AtomicLong(); var mismatch = new AtomicLong(); var err = new AtomicLong(); var firstBad = new ConcurrentLinkedQueue<String>();
        run(threads, id -> { for (int i = 0; i < per; i++) { String n = id + "-" + i;
            try (var r = base.path(n).queryParam("d", 15 + (i % 11)).request().get()) {
                String body = r.readEntity(String.class); int st = r.getStatus();
                Thread.sleep(2); Boolean rr = Srv.resumeResult.get(n);
                boolean gotOk = st == 200 && body.equals("ok:" + n), gotTo = st == 503 && body.equals("timeout:" + n);
                if (gotOk) okC.incrementAndGet(); else if (gotTo) toC.incrementAndGet(); else { err.incrementAndGet(); firstBad.add(st + " " + body); }
                if ((gotOk && Boolean.FALSE.equals(rr)) || (gotTo && Boolean.TRUE.equals(rr))) { mismatch.incrementAndGet(); firstBad.add("mismatch " + n + " " + st + " resume=" + rr); }
            } catch (Exception e) { err.incrementAndGet(); firstBad.add(String.valueOf(e)); } } });
        c.close();
        System.out.println("RESULT async ok=" + okC + " timeout=" + toC + " mismatch=" + mismatch + " failed=" + err + " resume true/false=" + Srv.resumedTrue + "/" + Srv.resumedFalse + " " + firstBad.stream().limit(4).toList());
    }

    /** clients SSE connections, then threads x per events published concurrently: every client should get all. */
    static void sse(int clients, int threads, int per) throws Exception {
        var c = ClientBuilder.newClient(); var t = c.target("http://127.0.0.1:" + PORT);
        var got = new ConcurrentHashMap<Integer, AtomicInteger>(); var closed = new AtomicInteger(); var errs = new ConcurrentLinkedQueue<String>();
        var srcs = new ArrayList<SseEventSource>();
        for (int k = 0; k < clients; k++) { int kk = k; got.put(k, new AtomicInteger());
            var s = SseEventSource.target(t.path("sse")).build();
            s.register(ev -> got.get(kk).incrementAndGet(), th -> errs.add(String.valueOf(th)), () -> closed.incrementAndGet());
            s.open(); srcs.add(s); }
        long dl = System.currentTimeMillis() + 10000; while (Srv.sinks.get() < clients && System.currentTimeMillis() < dl) Thread.sleep(10);
        run(threads, id -> { try (var r = t.path("pub/" + per).request().post(Entity.text("t" + id))) { r.readEntity(String.class); } });
        Thread.sleep(3000);
        int total = threads * per; var counts = new TreeMap<Integer, Integer>(); got.forEach((k, v) -> counts.put(k, v.get()));
        System.out.println("RESULT sse expected_each=" + total + " got=" + counts + " sinks=" + Srv.sinks + " closedCallbacks=" + closed + " errors=" + errs.stream().limit(3).toList());
        srcs.forEach(SseEventSource::close); c.close();
    }
}
