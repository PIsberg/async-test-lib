package com.example;

import feign.AsyncFeign;
import feign.Request;
import feign.Retryer;
import feign.http2client.Http2Client;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Agent-free async and interrupt probes: java -Dscenario=correct|cancel|interrupt com.example.AsyncProbe */
public final class AsyncProbe {
  static AsyncApi api(String url, Retryer r) {
    return AsyncFeign.<Object>builder().client(new Http2Client())
        .options(new Request.Options(5, TimeUnit.SECONDS, 10, TimeUnit.SECONDS, true))
        .retryer(r).errorDecoder(Stress.RETRY_503).target(AsyncApi.class, url);
  }

  static int correct(int threads, int per) throws Exception {
    try (Srv s = new Srv()) {
      AsyncApi api = api(s.url(), new Retryer.Default(5, 20, 4));
      ExecutorService ex = Executors.newFixedThreadPool(threads);
      AtomicInteger ok = new AtomicInteger(), bad = new AtomicInteger(), err = new AtomicInteger();
      List<Future<?>> fs = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        final int tt = t;
        fs.add(ex.submit(() -> {
          for (int i = 0; i < per; i++) {
            String id = tt + "-" + i;
            try {
              boolean flaky = i % 2 == 1;
              String r = (flaky ? api.flaky(id) : api.get(id, "v" + id)).get(20, TimeUnit.SECONDS);
              String want = flaky ? "/flaky/" + id + "|null|" + id + "|" : "/echo/" + id + "|q=v" + id + "|" + id + "|";
              if (r.equals(want)) ok.incrementAndGet(); else bad.incrementAndGet();
            } catch (Throwable e) { if (err.incrementAndGet() < 4) System.out.println("ERR " + e); }
          }
        }));
      }
      for (Future<?> f : fs) f.get();
      ex.shutdownNow();
      System.out.println("async correct ok=" + ok + " bad=" + bad + " err=" + err + " of " + threads * per);
      return bad.get() + err.get();
    }
  }

  /** Cancel while the retry sleeps: how many requests reach the server after the cancel? */
  static void cancel() throws Exception {
    try (Srv s = new Srv()) {
      s.failFirst = 1000;
      AsyncApi api = api(s.url(), new Retryer.Default(400, 400, 5));
      CompletableFuture<String> f = api.flaky("c1");
      while (s.hits.get() < 1) Thread.sleep(5);
      Thread.sleep(100);
      int atCancel = s.hits.get();
      boolean cancelled = f.cancel(true);
      Thread.sleep(2500);
      System.out.println("cancel: cancelled=" + cancelled + " done=" + f.isDone() + " isCancelled=" + f.isCancelled()
          + " hitsAtCancel=" + atCancel + " hitsAfter2.5s=" + s.hits.get());
    }
  }

  /** Interrupt a caller blocked in the sync retry sleep: is the flag kept, does the call end promptly? */
  static void interrupt(String kind) throws Exception {
    try (Srv s = new Srv()) {
      s.failFirst = 1000;
      Stress.SrvHolder.url = s.url();
      feign.Feign.Builder b = feign.Feign.builder().client(kind.equals("java11") ? new Http2Client() : new feign.Client.Default(null, null))
          .retryer(new Retryer.Default(2000, 2000, 5)).errorDecoder(Stress.RETRY_503);
      Api api = b.target(Api.class, s.url());
      Thread[] t = new Thread[1];
      Object[] res = new Object[2];
      t[0] = new Thread(() -> {
        long st = System.nanoTime();
        try { api.flaky("i1"); } catch (Throwable e) { res[0] = e.getClass().getSimpleName(); }
        res[1] = Thread.currentThread().isInterrupted() + " after " + (System.nanoTime() - st) / 1_000_000 + "ms";
      });
      t[0].start();
      while (s.hits.get() < 1) Thread.sleep(5);
      Thread.sleep(200);
      t[0].interrupt();
      t[0].join(10000);
      System.out.println("interrupt(" + kind + "): threw=" + res[0] + " flagKept=" + res[1] + " hits=" + s.hits.get());
    }
  }

  public static void main(String[] a) throws Exception {
    String sc = System.getProperty("scenario", "all");
    if (sc.equals("all") || sc.equals("correct")) correct(Integer.getInteger("threads", 16), Integer.getInteger("per", 100));
    if (sc.equals("all") || sc.equals("cancel")) cancel();
    if (sc.equals("all") || sc.equals("interrupt")) { interrupt("default"); interrupt("java11"); }
    System.exit(0);
  }
}
