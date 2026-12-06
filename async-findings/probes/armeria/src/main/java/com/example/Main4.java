package com.example;

import com.linecorp.armeria.client.*;
import com.linecorp.armeria.common.*;
import com.linecorp.armeria.server.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Fourth batch: server request-timeout race, factory close and double stop with traffic, RequestContext leaks. */
public class Main4 {
    public static void main(String[] a) throws Exception {
        String s = a.length > 0 ? a[0] : "all";
        int threads = Integer.getInteger("threads", 16);
        if (s.equals("timeout") || s.equals("all")) timeout(threads);
        if (s.equals("close") || s.equals("all")) close(threads);
        if (s.equals("ctx") || s.equals("all")) ctx(threads);
        System.exit(0);
    }

    /** Service replies after about the request timeout: each request must end with 200 or 503 and the body must match the status. */
    static void timeout(int threads) throws Exception {
        Server sv = Server.builder().http(0).requestTimeoutMillis(50).service("/t/{d}", (ctx, req) -> HttpResponse.of(CompletableFuture.supplyAsync(() -> HttpResponse.of("body"), CompletableFuture.delayedExecutor(Long.parseLong(ctx.pathParam("d")), TimeUnit.MILLISECONDS)))).build();
        sv.start().join();
        WebClient c = WebClient.builder("http://127.0.0.1:" + sv.activeLocalPort()).responseTimeoutMillis(0).build();
        ConcurrentHashMap<String, AtomicInteger> res = new ConcurrentHashMap<>(); AtomicLong hung = new AtomicLong(), bad = new AtomicLong();
        int per = Integer.getInteger("per", 300);
        ExecutorService ex = Executors.newFixedThreadPool(threads); var fs = new ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) fs.add(ex.submit(() -> { for (int i = 0; i < per; i++) { long d = 40 + (i % 20); try { var r = c.get("/t/" + d).aggregate().get(10, TimeUnit.SECONDS);
            int code = r.status().code(); boolean good = (code == 200 && r.contentUtf8().equals("body")) || (code == 503); if (!good) bad.incrementAndGet(); res.computeIfAbsent(String.valueOf(code), x -> new AtomicInteger()).incrementAndGet(); }
            catch (java.util.concurrent.TimeoutException e) { hung.incrementAndGet(); } catch (Exception e) { res.computeIfAbsent(e.getClass().getSimpleName(), x -> new AtomicInteger()).incrementAndGet(); } } return null; }));
        for (var f : fs) f.get(); ex.shutdown(); sv.stop().join();
        System.out.println("timeout results=" + res + " hung=" + hung + " badBodyOrStatus=" + bad);
    }

    /** ClientFactory.close and Server.stop called from several threads while requests are in flight: every request future must complete, every close must return. */
    static void close(int threads) throws Exception {
        int rounds = Integer.getInteger("per", 40);
        AtomicLong hung = new AtomicLong(), okReq = new AtomicLong(), failReq = new AtomicLong(), closeHung = new AtomicLong(), rounds_ = new AtomicLong();
        for (int r = 0; r < rounds; r++) {
            Server sv = Server.builder().http(0).gracefulShutdownTimeout(Duration.ZERO, Duration.ofMillis(100)).service("/s", (ctx, req) -> HttpResponse.of(CompletableFuture.supplyAsync(() -> HttpResponse.of("ok"), CompletableFuture.delayedExecutor(20, TimeUnit.MILLISECONDS)))).build();
            sv.start().join();
            ClientFactory cf = ClientFactory.builder().build();
            WebClient c = WebClient.builder("http://127.0.0.1:" + sv.activeLocalPort()).factory(cf).build();
            var futs = new ArrayList<CompletableFuture<AggregatedHttpResponse>>();
            for (int i = 0; i < 32; i++) futs.add(c.get("/s").aggregate());
            ExecutorService ex = Executors.newFixedThreadPool(4); var cl = new ArrayList<Future<?>>();
            cl.add(ex.submit(() -> { cf.closeAsync().join(); return null; })); cl.add(ex.submit(() -> { cf.close(); return null; }));
            cl.add(ex.submit(() -> { sv.stop().join(); return null; })); cl.add(ex.submit(() -> { sv.closeAsync().join(); return null; }));
            try { for (var f : cl) f.get(30, TimeUnit.SECONDS); } catch (java.util.concurrent.TimeoutException e) { closeHung.incrementAndGet(); } catch (ExecutionException e) { System.out.println("close threw " + e.getCause()); }
            for (var f : futs) { try { f.get(30, TimeUnit.SECONDS); okReq.incrementAndGet(); } catch (java.util.concurrent.TimeoutException e) { hung.incrementAndGet(); } catch (Exception e) { failReq.incrementAndGet(); } }
            ex.shutdown(); rounds_.incrementAndGet();
        }
        System.out.println("close rounds=" + rounds_ + " requestOk=" + okReq + " requestFailed=" + failReq + " requestHung=" + hung + " closeHung=" + closeHung);
    }

    /** After requests finish, no worker thread may still carry a RequestContext (a leaked ThreadLocal would attribute the next task's logs to a dead request). */
    static void ctx(int threads) throws Exception {
        Server sv = Server.builder().http(0).service("/c", (ctx, req) -> HttpResponse.of(req.aggregate().thenApply(r -> HttpResponse.of("ok")))).service("/b", (ctx, req) -> HttpResponse.of(CompletableFuture.supplyAsync(() -> HttpResponse.of("ok"), ctx.blockingTaskExecutor()))).build();
        sv.start().join();
        WebClient c = WebClient.of("http://127.0.0.1:" + sv.activeLocalPort());
        ExecutorService ex = Executors.newFixedThreadPool(threads); var fs = new ArrayList<Future<?>>();
        int per = Integer.getInteger("per", 300);
        for (int t = 0; t < threads; t++) fs.add(ex.submit(() -> { for (int i = 0; i < per; i++) { c.get(i % 2 == 0 ? "/c" : "/b").aggregate().thenApply(r -> r.contentUtf8()).thenAccept(x -> { }).get(20, TimeUnit.SECONDS); } return null; }));
        for (var f : fs) f.get();
        Thread.sleep(200);
        // probe every event loop of the common worker group and of the server's blocking executor
        Set<String> leaked = ConcurrentHashMap.newKeySet(); int probes = 0; CountDownLatch l = new CountDownLatch(0);
        List<CompletableFuture<Void>> pr = new ArrayList<>();
        for (var loop : CommonPools.workerGroup()) { var f = new CompletableFuture<Void>(); loop.execute(() -> { if (RequestContext.currentOrNull() != null) leaked.add("worker:" + Thread.currentThread().getName()); f.complete(null); }); pr.add(f); }
        for (int i = 0; i < 400; i++) { var f = new CompletableFuture<Void>(); CommonPools.blockingTaskExecutor().execute(() -> { if (RequestContext.currentOrNull() != null) leaked.add("blocking:" + Thread.currentThread().getName()); f.complete(null); }); pr.add(f); }
        for (var f : sv.config().serviceConfigs()) { }
        CompletableFuture.allOf(pr.toArray(new CompletableFuture[0])).get(20, TimeUnit.SECONDS);
        var srvBlocking = sv.config().blockingTaskExecutor(); List<CompletableFuture<Void>> pr2 = new ArrayList<>();
        for (int i = 0; i < 400; i++) { var f = new CompletableFuture<Void>(); srvBlocking.execute(() -> { if (RequestContext.currentOrNull() != null) leaked.add("srvblocking:" + Thread.currentThread().getName()); f.complete(null); }); pr2.add(f); }
        CompletableFuture.allOf(pr2.toArray(new CompletableFuture[0])).get(20, TimeUnit.SECONDS);
        ex.shutdown(); sv.stop().join();
        System.out.println("ctx probed workers=" + pr.size() + "+" + pr2.size() + " leaked=" + leaked);
    }
}
