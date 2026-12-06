package com.example;

import feign.Feign;
import feign.Request;
import feign.http2client.Http2Client;
import java.util.concurrent.*;

/** How many java.net.http.HttpClient instances does one Http2Client create when 16 threads make their first call at once with Options that differ from the wrapped client's? */
public final class ClientDup {
  static int selectors() {
    int n = 0;
    for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().contains("SelectorManager")) n++;
    return n;
  }

  public static void main(String[] a) throws Exception {
    int threads = Integer.getInteger("threads", 16), rounds = Integer.getInteger("rounds", 10);
    long extra = 0, worst = 0;
    try (Srv s = new Srv()) {
      for (int r = 0; r < rounds; r++) {
        // options with a 5 s connect timeout differ from the 10 s of the wrapped default client: a request-scoped client is built
        Api api = Feign.builder().client(new Http2Client())
            .options(new Request.Options(5, TimeUnit.SECONDS, 10, TimeUnit.SECONDS, true)).target(Api.class, s.url());
        int before = selectors();
        CyclicBarrier bar = new CyclicBarrier(threads);
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        for (int t = 0; t < threads; t++) { final int tt = t; ex.submit(() -> { bar.await(); return api.get("x" + tt, "q"); }); }
        ex.shutdown(); ex.awaitTermination(30, TimeUnit.SECONDS);
        int created = selectors() - before;
        System.out.println("round " + r + ": HttpClients created=" + created + " (1 expected)");
        extra += created - 1; worst = Math.max(worst, created);
      }
    }
    System.out.println("duplicates over " + rounds + " rounds = " + extra + ", worst round created " + worst);
    System.exit(0);
  }
}
