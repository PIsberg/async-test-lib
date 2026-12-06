package com.example;

import jakarta.ws.rs.client.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Agent-free repro: many threads issue async GETs through one shared JAX-RS Client against an embedded CXF server.
 * Counts replies that fail with the NPE from HttpClientHTTPConduit$HttpClientBodyPublisher.contentLength.
 * Usage: java -Dthreads=16 -Dper=2000 -cp ... com.example.AsyncRace
 */
public final class AsyncRace {
    public static void main(String[] a) throws Exception {
        int threads = Integer.getInteger("threads", 16), per = Integer.getInteger("per", 2000);
        boolean sync = Boolean.getBoolean("sync"); var bar = Boolean.getBoolean("barrier") ? new CyclicBarrier(threads) : null;
        var srv = new Srv();
        Client c = ClientBuilder.newClient(); var t = c.target(srv.url);
        var ok = new AtomicLong(); var npe = new AtomicLong(); var other = new AtomicLong(); var sample = new AtomicReference<Throwable>();
        var pool = Executors.newFixedThreadPool(threads); var go = new CountDownLatch(1); var done = new CountDownLatch(threads);
        long t0 = System.nanoTime();
        for (int i = 0; i < threads; i++) { int w = i; pool.execute(() -> {
            try { go.await(); } catch (InterruptedException e) { return; }
            for (int k = 0; k < per; k++) {
                var id = "w" + w + "_" + k;
                try {
                    if (bar != null) bar.await();
                    String r = sync ? t.path("r/echo").path(id).request().get(String.class)
                                    : t.path("r/echo").path(id).request().async().get(String.class).get(60, TimeUnit.SECONDS);
                    if (("ok:" + id).equals(r)) ok.incrementAndGet(); else other.incrementAndGet();
                } catch (Throwable e) {
                    if (String.valueOf(e).contains("contentLen") || String.valueOf(e.getCause()).contains("contentLen") || deep(e)) { npe.incrementAndGet(); sample.compareAndSet(null, e); }
                    else { other.incrementAndGet(); sample.compareAndSet(null, e); }
                }
            }
            done.countDown(); }); }
        go.countDown(); done.await();
        System.out.println("RESULT mode=" + (sync ? "sync" : "async") + " ok=" + ok + " npe=" + npe + " other=" + other + " ms=" + (System.nanoTime() - t0) / 1_000_000);
        if (sample.get() != null) sample.get().printStackTrace(System.out);
        pool.shutdownNow(); c.close(); srv.stop(); System.exit(0);
    }
    static boolean deep(Throwable e) { for (var x = e; x != null; x = x.getCause()) if (x instanceof NullPointerException && String.valueOf(x.getMessage()).contains("contentLen")) return true; return false; }
}
