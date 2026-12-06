package com.example;

import com.linecorp.armeria.client.*;
import com.linecorp.armeria.client.limit.*;
import com.linecorp.armeria.client.endpoint.*;
import com.linecorp.armeria.common.*;
import com.linecorp.armeria.server.*;
import com.linecorp.armeria.server.throttling.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Second batch: concurrency limits, throttling, load balancing, dynamic endpoint groups. */
public class Main2 {
    public static void main(String[] a) throws Exception {
        String s = a.length > 0 ? a[0] : "all";
        int threads = Integer.getInteger("threads", 16);
        if (s.equals("limit") || s.equals("all")) limit(threads);
        if (s.equals("throttle") || s.equals("all")) throttle(threads);
        if (s.equals("lb") || s.equals("all")) lb(threads);
        if (s.equals("dyn") || s.equals("all")) dyn(threads);
        System.exit(0);
    }

    /** ConcurrencyLimitingClient(maxConcurrency=4): the server must never see more than 4 requests at once, and none may be lost. */
    static void limit(int threads) throws Exception {
        AtomicInteger conc = new AtomicInteger(), maxConc = new AtomicInteger();
        Server sv = Server.builder().http(0).service("/s", (ctx, req) -> { int c = conc.incrementAndGet(); maxConc.accumulateAndGet(c, Math::max);
            return HttpResponse.of(CompletableFuture.supplyAsync(() -> { conc.decrementAndGet(); return HttpResponse.of("ok"); }, CompletableFuture.delayedExecutor(5, TimeUnit.MILLISECONDS))); }).build();
        sv.start().join();
        int limit = 4;
        WebClient c = WebClient.builder("http://127.0.0.1:" + sv.activeLocalPort()).decorator(ConcurrencyLimitingClient.newDecorator(limit)).build();
        AtomicLong ok = new AtomicLong(), failed = new AtomicLong();
        ExecutorService ex = Executors.newFixedThreadPool(threads); var fs = new ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) fs.add(ex.submit(() -> { for (int i = 0; i < Integer.getInteger("per", 300); i++) { try { c.get("/s").aggregate().get(30, TimeUnit.SECONDS); ok.incrementAndGet(); } catch (Exception e) { failed.incrementAndGet(); } } return null; }));
        for (var f : fs) f.get();
        ex.shutdown(); sv.stop().join();
        System.out.println("limit max=" + limit + " maxConcurrentAtServer=" + maxConc + " ok=" + ok + " failed=" + failed);
    }

    /** ThrottlingService with rateLimiting(100/s): accepted requests over T seconds must not exceed the rate by more than a burst. */
    static void throttle(int threads) throws Exception {
        Server sv = Server.builder().http(0).service("/t", ((HttpService) (ctx, req) -> HttpResponse.of("ok")).decorate(ThrottlingService.newDecorator(ThrottlingStrategy.rateLimiting(100.0)))).build();
        sv.start().join();
        WebClient c = WebClient.of("http://127.0.0.1:" + sv.activeLocalPort());
        int secs = Integer.getInteger("secs", 5); long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(secs), t0 = System.nanoTime();
        AtomicLong ok = new AtomicLong(), rej = new AtomicLong();
        ExecutorService ex = Executors.newFixedThreadPool(threads); var fs = new ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) fs.add(ex.submit(() -> { while (System.nanoTime() < end) { try { int code = c.get("/t").aggregate().get(30, TimeUnit.SECONDS).status().code(); if (code == 200) ok.incrementAndGet(); else rej.incrementAndGet(); } catch (Exception e) { } } return null; }));
        for (var f : fs) f.get();
        double el = (System.nanoTime() - t0) / 1e9;
        ex.shutdown(); sv.stop().join();
        System.out.println("throttle rate=100/s elapsed=" + el + "s accepted=" + ok + " (" + (ok.get() / el) + "/s) rejected=" + rej);
    }

    /** Round-robin and weighted round-robin selection from many threads: counts per endpoint. */
    static void lb(int threads) throws Exception {
        for (String kind : new String[] {"rr", "wrr"}) {
            List<Endpoint> eps = List.of(Endpoint.of("a.test", 80).withWeight(kind.equals("rr") ? 1000 : 100), Endpoint.of("b.test", 80).withWeight(kind.equals("rr") ? 1000 : 200), Endpoint.of("c.test", 80).withWeight(kind.equals("rr") ? 1000 : 300));
            EndpointGroup g = EndpointGroup.of(kind.equals("rr") ? EndpointSelectionStrategy.roundRobin() : EndpointSelectionStrategy.weightedRoundRobin(), eps);
            g.whenReady().join();
            ConcurrentHashMap<String, AtomicLong> cnt = new ConcurrentHashMap<>();
            int per = Integer.getInteger("per", 200_000);
            ExecutorService ex = Executors.newFixedThreadPool(threads); var fs = new ArrayList<Future<?>>();
            var ctx = com.linecorp.armeria.client.ClientRequestContext.of(HttpRequest.of(HttpMethod.GET, "/"));
            for (int t = 0; t < threads; t++) fs.add(ex.submit(() -> { for (int i = 0; i < per; i++) { Endpoint e = g.selectNow(ctx); if (e != null) cnt.computeIfAbsent(e.host(), x -> new AtomicLong()).incrementAndGet(); } return null; }));
            for (var f : fs) f.get();
            ex.shutdown();
            System.out.println("lb " + kind + " total=" + (long) threads * per + " counts=" + new TreeMap<>(cnt));
        }
    }

    static class Dyn extends DynamicEndpointGroup { Dyn() { super(EndpointSelectionStrategy.roundRobin()); } public void add(Endpoint e) { addEndpoint(e); } public void remove(Endpoint e) { removeEndpoint(e); } }

    /** DynamicEndpointGroup: add and remove endpoints from one thread while others select; selection must never return a removed-and-never-readded endpoint after the removal completed, or throw. */
    static void dyn(int threads) throws Exception {
        Dyn g = new Dyn();
        g.add(Endpoint.of("keep.test", 80));
        var ctx = com.linecorp.armeria.client.ClientRequestContext.of(HttpRequest.of(HttpMethod.GET, "/"));
        AtomicBoolean stop = new AtomicBoolean(); AtomicLong sel = new AtomicLong(), nul = new AtomicLong(), stale = new AtomicLong(), err = new AtomicLong();
        AtomicReference<String> removed = new AtomicReference<>("");
        ExecutorService ex = Executors.newFixedThreadPool(threads); var fs = new ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) fs.add(ex.submit(() -> { while (!stop.get()) { try { String rm = removed.get(); Endpoint e = g.selectNow(ctx); sel.incrementAndGet();
            if (e == null) nul.incrementAndGet(); else if (e.host().equals(rm) && removed.get().equals(rm) && e.host().startsWith("tmp")) stale.incrementAndGet(); } catch (Throwable e) { err.incrementAndGet(); } } return null; }));
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(Integer.getInteger("secs", 5));
        for (int i = 0; System.nanoTime() < until; i++) { Endpoint e = Endpoint.of("tmp" + i + ".test", 80); g.add(e); g.remove(e); removed.set(e.host()); }
        stop.set(true); for (var f : fs) f.get(); ex.shutdown();
        System.out.println("dyn selects=" + sel + " null=" + nul + " staleAfterRemoval=" + stale + " errors=" + err + " finalEndpoints=" + g.endpoints());
    }
}
