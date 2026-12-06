package com.example;
import io.helidon.webclient.api.WebClient;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Agent-free probes, run from tests and from main. */
final class Plain {
  /** Shared client, N threads x M GETs; each reply must carry its own id. Returns wrong count. */
  static String echo(WebClient c, int threads, int per) throws Exception {
    AtomicInteger ok = new AtomicInteger(), wrong = new AtomicInteger(), err = new AtomicInteger();
    ExecutorService ex = Executors.newFixedThreadPool(threads);
    CountDownLatch go = new CountDownLatch(1);
    for (int t = 0; t < threads; t++) { int tt = t; ex.submit(() -> { try { go.await(); } catch (Exception e) {}
      for (int i = 0; i < per; i++) { String id = tt + "-" + i;
        try { String b = c.get("/echo/" + id).requestEntity(String.class);
          if (b.equals("echo:" + id)) ok.incrementAndGet(); else { wrong.incrementAndGet(); System.out.println("WRONG want " + id + " got " + b); }
        } catch (Throwable e) { err.incrementAndGet(); System.out.println("ERR " + e); } } }); }
    go.countDown(); ex.shutdown(); ex.awaitTermination(120, TimeUnit.SECONDS);
    return "ok=" + ok + " wrong=" + wrong + " err=" + err;
  }
  /** POST unique bodies, bodies of varying size. */
  static String post(WebClient c, int threads, int per) throws Exception {
    AtomicInteger ok = new AtomicInteger(), wrong = new AtomicInteger(), err = new AtomicInteger();
    ExecutorService ex = Executors.newFixedThreadPool(threads);
    for (int t = 0; t < threads; t++) { int tt = t; ex.submit(() -> {
      for (int i = 0; i < per; i++) { String body = (tt + "-" + i + ";").repeat(1 + (i * 37) % 5000);
        try { String b = c.post("/post").submit(body, String.class).entity();
          if (b.equals("post:" + body)) ok.incrementAndGet(); else { wrong.incrementAndGet(); System.out.println("WRONG post " + tt + "-" + i + " len " + b.length() + " want " + (5 + body.length())); }
        } catch (Throwable e) { err.incrementAndGet(); System.out.println("ERR " + e); } } }); }
    ex.shutdown(); ex.awaitTermination(120, TimeUnit.SECONDS);
    return "ok=" + ok + " wrong=" + wrong + " err=" + err;
  }
  public static void main(String[] a) throws Exception {
    try (Srv s = new Srv()) { WebClient c = s.client();
      System.out.println("echo " + echo(c, 16, 500)); System.out.println("post " + post(c, 16, 200)); }
  }
}
