package com.example;
import io.helidon.http.sse.SseEvent;
import io.helidon.webclient.api.*;
import io.helidon.webclient.sse.SseSource;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Many concurrent SSE subscriptions over one shared client: each stream must carry its own ids, in order, complete. */
final class Sse {
  static String run(WebClient c, int threads, int per) throws Exception {
    AtomicInteger ok = new AtomicInteger(), bad = new AtomicInteger(), err = new AtomicInteger();
    ExecutorService ex = Executors.newFixedThreadPool(threads); List<Future<?>> fs = new ArrayList<>();
    for (int t = 0; t < threads; t++) { int tt = t; fs.add(ex.submit(() -> { for (int i = 0; i < per; i++) {
      String id = tt + "-" + i; List<String> got = new ArrayList<>();
      try (var r = c.get("/sse/" + id).request()) { r.source(SseSource.TYPE, e -> got.add(e.data(String.class))); }
      catch (Throwable e) { err.incrementAndGet(); System.out.println("ERR sse " + e); continue; }
      boolean good = got.size() == 40; for (int k = 0; good && k < 40; k++) good = got.get(k).equals(id + ":" + k);
      if (good) ok.incrementAndGet(); else { bad.incrementAndGet(); System.out.println("BAD sse " + id + " got " + got.size() + " first=" + (got.isEmpty() ? null : got.get(0))); }
    } })); }
    for (Future<?> f : fs) f.get(120, TimeUnit.SECONDS); ex.shutdown();
    return "ok=" + ok + " bad=" + bad + " err=" + err;
  }
}
