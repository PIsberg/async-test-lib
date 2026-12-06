package com.example;

import com.linecorp.armeria.client.*;
import com.linecorp.armeria.client.circuitbreaker.*;
import com.linecorp.armeria.client.retry.*;
import com.linecorp.armeria.common.*;
import com.linecorp.armeria.server.*;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Plain-Java scenarios against Armeria's embedded server on localhost. */
public class Main {
    public static void main(String[] a) throws Exception {
        String s = a.length > 0 ? a[0] : "all";
        int threads = Integer.getInteger("threads", 16), per = Integer.getInteger("per", 500);
        if (s.equals("echo") || s.equals("all")) echo(threads, per);
        if (s.equals("retry") || s.equals("all")) retry(threads, per);
        if (s.equals("cb") || s.equals("all")) cb(threads, per);
        if (s.equals("churn") || s.equals("all")) churn(threads, per);
        if (s.equals("stream") || s.equals("all")) stream(threads, Math.min(per, 200));
        if (s.equals("reconf") || s.equals("all")) reconf(threads);
        if (s.equals("shutdown") || s.equals("all")) shutdown();
        System.exit(0);
    }

    static Server echoServer() throws Exception {
        Server sv = Server.builder().http(0)
            .service("/echo/{id}", (ctx, req) -> HttpResponse.of("id=" + ctx.pathParam("id")))
            .service("/post", (ctx, req) -> HttpResponse.of(req.aggregate().thenApply(r -> HttpResponse.of("len=" + r.content().length() + ":" + r.contentUtf8().hashCode()))))
            .build();
        sv.start().join();
        return sv;
    }

    static void echo(int threads, int per) throws Exception {
        Server sv = echoServer();
        WebClient c = WebClient.of("http://127.0.0.1:" + sv.activeLocalPort());
        AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong();
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        var fs = new java.util.ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) { int tt = t; fs.add(ex.submit(() -> { go.await();
            for (int i = 0; i < per; i++) { String id = tt + "-" + i; try {
                String got = (i % 2 == 0) ? c.get("/echo/" + id).aggregate().get(20, TimeUnit.SECONDS).contentUtf8()
                    : c.post("/post", "x".repeat(i % 1000) + id).aggregate().get(20, TimeUnit.SECONDS).contentUtf8();
                String want = (i % 2 == 0) ? "id=" + id : "len=" + ((i % 1000) + id.length()) + ":" + ("x".repeat(i % 1000) + id).hashCode();
                if (got.equals(want)) ok.incrementAndGet(); else wrong.incrementAndGet();
            } catch (Exception e) { failed.incrementAndGet(); } } return null; })); }
        go.countDown(); for (var f : fs) f.get();
        ex.shutdown(); sv.stop().join();
        System.out.println("echo ok=" + ok + " wrong=" + wrong + " failed=" + failed);
    }

    static void retry(int threads, int per) throws Exception {
        // every request fails with 503 on its first attempt (per request id) and succeeds on the second
        ConcurrentHashMap<String, AtomicInteger> seen = new ConcurrentHashMap<>();
        Server sv = Server.builder().http(0).service("/r/{id}", (ctx, req) -> {
            int n = seen.computeIfAbsent(ctx.pathParam("id"), k -> new AtomicInteger()).incrementAndGet();
            return n == 1 ? HttpResponse.of(503) : HttpResponse.of("n=" + n);
        }).build();
        sv.start().join();
        WebClient c = WebClient.builder("http://127.0.0.1:" + sv.activeLocalPort())
            .decorator(RetryingClient.builder(RetryRule.onServerErrorStatus()).maxTotalAttempts(3).newDecorator()).build();
        AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong();
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        var fs = new java.util.ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) { int tt = t; fs.add(ex.submit(() -> {
            for (int i = 0; i < per; i++) { try {
                String got = c.get("/r/" + tt + "-" + i).aggregate().get(20, TimeUnit.SECONDS).contentUtf8();
                if (got.equals("n=2")) ok.incrementAndGet(); else wrong.incrementAndGet();
            } catch (Exception e) { failed.incrementAndGet(); } } return null; })); }
        for (var f : fs) f.get();
        long extra = seen.values().stream().filter(x -> x.get() != 2).count();
        ex.shutdown(); sv.stop().join();
        System.out.println("retry ok=" + ok + " wrong=" + wrong + " failed=" + failed + " serverSawNot2=" + extra);
    }

    static void cb(int threads, int per) throws Exception {
        long T0 = System.nanoTime(); ConcurrentLinkedQueue<Long> times = new ConcurrentLinkedQueue<>();
        AtomicInteger hits = new AtomicInteger(), conc = new AtomicInteger(), maxConc = new AtomicInteger();
        Server sv = Server.builder().http(0).service("/f", (ctx, req) -> HttpResponse.of(CompletableFuture.supplyAsync(() -> {
            hits.incrementAndGet(); times.add((System.nanoTime() - T0) / 1_000_000); int c = conc.incrementAndGet(); maxConc.accumulateAndGet(c, Math::max);
            try { Thread.sleep(20); } catch (InterruptedException e) { }
            conc.decrementAndGet(); return HttpResponse.of(500); }))).build();
        sv.start().join();
        long openMs = 300;
        CircuitBreaker br = CircuitBreaker.builder("cb").failureRateThreshold(0.5).minimumRequestThreshold(10)
            .circuitOpenWindow(Duration.ofMillis(openMs)).counterSlidingWindow(Duration.ofSeconds(10)).counterUpdateInterval(Duration.ofMillis(Long.getLong("upd", 1000))).build();
        WebClient c = WebClient.builder("http://127.0.0.1:" + sv.activeLocalPort())
            .decorator(CircuitBreakerClient.newDecorator(br, CircuitBreakerRule.onServerErrorStatus())).build();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(Integer.getInteger("secs", 5)), t0 = System.nanoTime();
        AtomicLong rejected = new AtomicLong(), served = new AtomicLong();
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        var fs = new java.util.ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) fs.add(ex.submit(() -> { while (System.nanoTime() < end) { try {
            c.get("/f").aggregate().get(20, TimeUnit.SECONDS); served.incrementAndGet(); }
            catch (Exception e) { if (String.valueOf(e).contains("FailFast")) rejected.incrementAndGet(); } } return null; }));
        for (var f : fs) f.get();
        long windows = (System.nanoTime() - t0) / TimeUnit.MILLISECONDS.toNanos(openMs) + 1;
        ex.shutdown(); sv.stop().join();
        java.util.TreeMap<Long,Integer> hist = new java.util.TreeMap<>(); for (long t : times) hist.merge(t / 100, 1, Integer::sum);
        System.out.println("cb hits per 100ms bucket " + hist);
        System.out.println("cb serverHits=" + hits + " expectedAtMost~" + (10 + threads + windows) + " halfOpenWindows~" + windows + " rejected=" + rejected + " served=" + served + " maxConcurrentAtServer=" + maxConc);
    }

    /** Short-lived connections: both sides recycle after a few requests. Every GET is idempotent, so none should fail. */
    static void churn(int threads, int per) throws Exception {
        for (SessionProtocol proto : new SessionProtocol[] {SessionProtocol.H1C, SessionProtocol.H2C}) {
            Server sv = Server.builder().http(0).maxNumRequestsPerConnection(Integer.getInteger("srvmax", 3)).idleTimeoutMillis(Long.getLong("sidle", 200))
                .service("/echo/{id}", (ctx, req) -> HttpResponse.of("id=" + ctx.pathParam("id"))).build();
            sv.start().join();
            ClientFactory cf = ClientFactory.builder().maxNumRequestsPerConnection(Integer.getInteger("climax", 2)).idleTimeoutMillis(Long.getLong("cidle", 150)).build();
            WebClient c = WebClient.builder(proto, Endpoint.of("127.0.0.1", sv.activeLocalPort())).factory(cf).build();
            AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong(); ConcurrentHashMap<String, AtomicInteger> errs = new ConcurrentHashMap<>();
            ExecutorService ex = Executors.newFixedThreadPool(threads);
            var fs = new java.util.ArrayList<Future<?>>();
            for (int t = 0; t < threads; t++) { int tt = t; fs.add(ex.submit(() -> {
                for (int i = 0; i < per; i++) { String id = tt + "-" + i; try {
                    String got = c.get("/echo/" + id).aggregate().get(20, TimeUnit.SECONDS).contentUtf8();
                    if (got.equals("id=" + id)) ok.incrementAndGet(); else wrong.incrementAndGet();
                } catch (Exception e) { failed.incrementAndGet(); Throwable r = e; while (r.getCause() != null) r = r.getCause(); errs.computeIfAbsent(r.getClass().getSimpleName() + ":" + r.getMessage(), x -> new AtomicInteger()).incrementAndGet(); } } return null; })); }
            for (var f : fs) f.get();
            ex.shutdown(); cf.closeAsync().join(); sv.stop().join();
            System.out.println("churn " + proto + " ok=" + ok + " wrong=" + wrong + " failed=" + failed + " " + errs);
        }
    }

    /** Streaming POST: the client writes numbered chunks from a second thread, the server counts and checksums what it receives. */
    static void stream(int threads, int per) throws Exception {
        Server sv = Server.builder().http(0).requestTimeoutMillis(0).maxRequestLength(0).service("/up", (ctx, req) -> HttpResponse.of(req.aggregate().thenApply(r -> HttpResponse.of("n=" + r.content().length() + ":" + java.util.Arrays.hashCode(r.content().array()))))).build();
        sv.start().join();
        WebClient c = WebClient.builder("http://127.0.0.1:" + sv.activeLocalPort()).responseTimeoutMillis(0).build();
        AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong();
        ExecutorService ex = Executors.newFixedThreadPool(threads * 2);
        var fs = new java.util.ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) { int tt = t; fs.add(ex.submit(() -> {
            for (int i = 0; i < per; i++) { try {
                HttpRequestWriter w = HttpRequest.streaming(HttpMethod.POST, "/up");
                var resp = c.execute(w).aggregate();
                java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
                int chunks = 1 + (i % 20);
                ex.submit(() -> { try { for (int k = 0; k < chunks; k++) { byte[] b = ("c" + tt + "-" + k + ";").getBytes(); synchronized (all) { all.write(b); } w.write(HttpData.wrap(b)); } w.close(); } catch (Exception e) { w.abort(e); } });
                String got = resp.get(20, TimeUnit.SECONDS).contentUtf8();
                byte[] sent; synchronized (all) { sent = all.toByteArray(); }
                String want = "n=" + sent.length + ":" + java.util.Arrays.hashCode(sent);
                if (got.equals(want)) ok.incrementAndGet(); else wrong.incrementAndGet();
            } catch (Exception e) { failed.incrementAndGet(); } } return null; })); }
        for (var f : fs) f.get();
        ex.shutdown(); sv.stop().join();
        System.out.println("stream ok=" + ok + " wrong=" + wrong + " failed=" + failed);
    }

    /** Server.reconfigure while requests flow: the old and new route must both answer, never a 404 for a route present in both configs. */
    static void reconf(int threads) throws Exception {
        Server sv = Server.builder().http(0).service("/stable", (ctx, req) -> HttpResponse.of("stable")).build();
        sv.start().join();
        WebClient c = WebClient.of("http://127.0.0.1:" + sv.activeLocalPort());
        AtomicLong maxLat = new AtomicLong(); AtomicBoolean stop = new AtomicBoolean(); AtomicLong ok = new AtomicLong(), bad = new AtomicLong(), failed = new AtomicLong(); ConcurrentHashMap<String, AtomicInteger> codes = new ConcurrentHashMap<>();
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        var fs = new java.util.ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) fs.add(ex.submit(() -> { while (!stop.get()) { try {
            long q0 = System.nanoTime(); var r = c.get("/stable").aggregate().get(20, TimeUnit.SECONDS); maxLat.accumulateAndGet((System.nanoTime() - q0) / 1_000_000, Math::max);
            if (r.status().code() == 200 && r.contentUtf8().equals("stable")) ok.incrementAndGet(); else { bad.incrementAndGet(); codes.computeIfAbsent(r.status().toString(), x -> new AtomicInteger()).incrementAndGet(); }
        } catch (Exception e) { failed.incrementAndGet(); } } return null; }));
        c.get("/stable").aggregate().join(); Thread.sleep(300); int n = 0; long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(Integer.getInteger("secs", 5));
        long r0 = System.nanoTime(); for (int i = 0; System.nanoTime() < until; i++) { n++; final int ii = i; sv.reconfigure(b -> { b.service("/stable", (ctx, req) -> HttpResponse.of("stable")); b.service("/extra" + (ii % 3), (ctx, req) -> HttpResponse.of("x")); }); }
        long reconfMs = (System.nanoTime() - r0) / 1_000_000; stop.set(true); for (var f : fs) f.get();
        ex.shutdown(); sv.stop().join();
        System.out.println("reconf reconfigures=" + n + " in " + reconfMs + "ms maxRequestLatencyMs=" + maxLat + " ok=" + ok + " bad=" + bad + " failed=" + failed + " " + codes);
    }

    static void shutdown() throws Exception {
        int n = Integer.getInteger("inflight", 64);
        AtomicInteger started = new AtomicInteger();
        Server sv = Server.builder().http(0).gracefulShutdownTimeout(Duration.ofMillis(200), Duration.ofSeconds(10))
            .service("/slow/{id}", (ctx, req) -> { started.incrementAndGet(); return HttpResponse.of(CompletableFuture.supplyAsync(() -> HttpResponse.of("done" + ctx.pathParam("id")), CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS))); }).build();
        sv.start().join();
        WebClient c = WebClient.of("http://127.0.0.1:" + sv.activeLocalPort());
        var fs = new java.util.ArrayList<CompletableFuture<AggregatedHttpResponse>>();
        for (int i = 0; i < n; i++) fs.add(c.get("/slow/" + i).aggregate());
        while (started.get() < n) Thread.sleep(5);
        sv.stop().join();
        long ok = 0, wrong = 0, failed = 0;
        for (int i = 0; i < n; i++) { try { var r = fs.get(i).get(20, TimeUnit.SECONDS); if (r.contentUtf8().equals("done" + i)) ok++; else wrong++; } catch (Exception e) { failed++; } }
        System.out.println("shutdown inflight=" + n + " ok=" + ok + " wrong=" + wrong + " failed=" + failed);
    }
}
