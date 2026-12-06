package com.example;

import com.linecorp.armeria.client.*;
import com.linecorp.armeria.client.retry.*;
import com.linecorp.armeria.common.*;
import com.linecorp.armeria.common.stream.*;
import com.linecorp.armeria.server.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.reactivestreams.*;

/** Third batch: stream duplicator, abort/close races on writers, per-attempt retry timeouts. */
public class Main3 {
    public static void main(String[] a) throws Exception {
        String s = a.length > 0 ? a[0] : "all";
        int threads = Integer.getInteger("threads", 16);
        if (s.equals("dup") || s.equals("all")) dup(threads);
        if (s.equals("abort") || s.equals("all")) abort(threads);
        if (s.equals("rto") || s.equals("all")) rto(threads);
        System.exit(0);
    }

    static StreamMessage<HttpObject> drainTo(StreamMessage<HttpObject> m, List<String> sink, CompletableFuture<Void> done) {
        m.subscribe(new Subscriber<HttpObject>() {
            Subscription sub;
            public void onSubscribe(Subscription s) { sub = s; s.request(1); }
            public void onNext(HttpObject o) { if (o instanceof HttpData d) sink.add(d.toStringUtf8()); sub.request(1); }
            public void onError(Throwable t) { done.completeExceptionally(t); }
            public void onComplete() { done.complete(null); }
        });
        return m;
    }

    /** StreamMessageDuplicator: N children subscribe at random times while one thread writes M chunks. Every child must see all M chunks in order. */
    static void dup(int threads) throws Exception {
        int rounds = Integer.getInteger("per", 300), kids = 6, chunks = 50;
        AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), hung = new AtomicLong();
        ExecutorService ex = Executors.newFixedThreadPool(threads * 2); var fs = new ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) fs.add(ex.submit(() -> { Random rnd = new Random();
            for (int r = 0; r < rounds; r++) {
                HttpRequestWriter w = HttpRequest.streaming(HttpMethod.POST, "/x");
                var d = w.toDuplicator();
                List<List<String>> sinks = new ArrayList<>(); List<CompletableFuture<Void>> dones = new ArrayList<>();
                var writer = ex.submit(() -> { for (int k = 0; k < chunks; k++) { w.write(HttpData.ofUtf8("c" + k)); if (k % 7 == 0) Thread.yield(); } w.close(); });
                for (int k = 0; k < kids; k++) { var sink = Collections.synchronizedList(new ArrayList<String>()); var done = new CompletableFuture<Void>(); sinks.add(sink); dones.add(done);
                    if (rnd.nextBoolean()) Thread.yield(); drainTo(d.duplicate(), sink, done); }
                d.close();
                try { writer.get(30, TimeUnit.SECONDS); for (var done : dones) done.get(30, TimeUnit.SECONDS);
                    boolean good = true; for (var sink : sinks) { if (sink.size() != chunks) { good = false; break; } for (int k = 0; k < chunks; k++) if (!sink.get(k).equals("c" + k)) { good = false; break; } }
                    if (good) ok.incrementAndGet(); else wrong.incrementAndGet();
                } catch (java.util.concurrent.TimeoutException e) { hung.incrementAndGet(); } catch (Exception e) { wrong.incrementAndGet(); }
            } return null; }));
        for (var f : fs) f.get(); ex.shutdown();
        System.out.println("dup rounds ok=" + ok + " wrong=" + wrong + " hung=" + hung);
    }

    /** One writer thread and one aborting thread race on the same HttpResponseWriter: whenComplete must always complete and the subscriber must see onError or onComplete exactly once. */
    static void abort(int threads) throws Exception {
        int rounds = Integer.getInteger("per", 2000);
        AtomicLong completed = new AtomicLong(), hung = new AtomicLong(), twice = new AtomicLong(), errs = new AtomicLong();
        ExecutorService ex = Executors.newFixedThreadPool(threads * 2); var fs = new ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) fs.add(ex.submit(() -> { Random rnd = new Random();
            for (int r = 0; r < rounds; r++) {
                HttpResponseWriter w = HttpResponse.streaming();
                AtomicInteger terminal = new AtomicInteger(); CompletableFuture<Void> term = new CompletableFuture<>();
                w.subscribe(new Subscriber<HttpObject>() { Subscription s;
                    public void onSubscribe(Subscription s) { this.s = s; s.request(Long.MAX_VALUE); }
                    public void onNext(HttpObject o) { }
                    public void onError(Throwable t) { if (terminal.incrementAndGet() > 1) twice.incrementAndGet(); errs.incrementAndGet(); term.complete(null); }
                    public void onComplete() { if (terminal.incrementAndGet() > 1) twice.incrementAndGet(); term.complete(null); } });
                CountDownLatch go = new CountDownLatch(1);
                var wr = ex.submit(() -> { go.await(); w.write(ResponseHeaders.of(200)); for (int k = 0; k < 20; k++) w.tryWrite(HttpData.ofUtf8("d" + k)); w.close(); return null; });
                var ab = ex.submit(() -> { go.await(); if (rnd.nextBoolean()) Thread.yield(); w.abort(new IllegalStateException("x")); return null; });
                go.countDown();
                try { wr.get(30, TimeUnit.SECONDS); } catch (ExecutionException e) { /* writing after abort may throw ClosedStreamException */ }
                ab.get(30, TimeUnit.SECONDS);
                try { w.whenComplete().handle((v, e) -> null).get(10, TimeUnit.SECONDS); term.get(10, TimeUnit.SECONDS); completed.incrementAndGet(); } catch (java.util.concurrent.TimeoutException e) { hung.incrementAndGet(); }
            } return null; }));
        for (var f : fs) f.get(); ex.shutdown();
        System.out.println("abort rounds completed=" + completed + " hung=" + hung + " terminalTwice=" + twice + " onError=" + errs);
    }

    /** Per-attempt response timeout with retry: first attempt is slow (answers 'first' after 400 ms), later ones fast. Result must be 'second', never the late 'first'. */
    static void rto(int threads) throws Exception {
        ConcurrentHashMap<String, AtomicInteger> seen = new ConcurrentHashMap<>();
        Server sv = Server.builder().http(0).service("/r/{id}", (ctx, req) -> { int n = seen.computeIfAbsent(ctx.pathParam("id"), k -> new AtomicInteger()).incrementAndGet();
            return n == 1 ? HttpResponse.of(CompletableFuture.supplyAsync(() -> HttpResponse.of("first"), CompletableFuture.delayedExecutor(400, TimeUnit.MILLISECONDS))) : HttpResponse.of("second" + n); }).build();
        sv.start().join();
        WebClient c = WebClient.builder("http://127.0.0.1:" + sv.activeLocalPort()).responseTimeoutMillis(0).decorator(RetryingClient.builder(RetryRule.builder().onException().thenBackoff(Backoff.fixed(1))).maxTotalAttempts(4).responseTimeoutMillisForEachAttempt(100).newDecorator()).build();
        AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong(); ConcurrentHashMap<String, AtomicInteger> got = new ConcurrentHashMap<>();
        int per = Integer.getInteger("per", 30);
        ExecutorService ex = Executors.newFixedThreadPool(threads); var fs = new ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) { int tt = t; fs.add(ex.submit(() -> { for (int i = 0; i < per; i++) { try { String s = c.get("/r/" + tt + "-" + i).aggregate().get(30, TimeUnit.SECONDS).contentUtf8();
            got.computeIfAbsent(s, x -> new AtomicInteger()).incrementAndGet(); if (s.equals("second2")) ok.incrementAndGet(); else wrong.incrementAndGet(); } catch (Exception e) { failed.incrementAndGet(); } } return null; })); }
        for (var f : fs) f.get();
        Thread.sleep(600);
        ex.shutdown(); sv.stop().join();
        System.out.println("rto ok=" + ok + " wrong=" + wrong + " failed=" + failed + " bodies=" + got + " serverAttemptsDistinct=" + seen.values().stream().map(AtomicInteger::get).collect(java.util.stream.Collectors.groupingBy(x -> x, java.util.stream.Collectors.counting())));
    }
}
