package com.example;
import io.helidon.webclient.api.*;
import io.helidon.webclient.http1.Http1ClientResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Requests that end badly (interrupt, timeout, abandoned entity), then a check that later requests on the same client get their own reply. */
final class Abuse {
  static String check(WebClient c, String id) {
    try { String b = c.get("/echo/" + id).requestEntity(String.class); return b.equals("echo:" + id) ? null : "WRONG want " + id + " got " + b.substring(0, Math.min(40, b.length())); }
    catch (Throwable e) { return "ERR " + id + " " + e; }
  }

  /** Threads are interrupted mid-request; every follow-up request on the shared client must get its own reply. */
  static String interrupted(WebClient c, int threads, int rounds) throws Exception {
    AtomicInteger wrong = new AtomicInteger(), err = new AtomicInteger(), ok = new AtomicInteger(), interruptedOk = new AtomicInteger();
    ExecutorService ex = Executors.newFixedThreadPool(threads);
    List<Future<?>> fs = new ArrayList<>();
    for (int t = 0; t < threads; t++) { int tt = t; fs.add(ex.submit(() -> {
      for (int i = 0; i < rounds; i++) {
        Thread me = Thread.currentThread();
        Thread.startVirtualThread(() -> { Srv.sleep(5 + ThreadLocalRandom.current().nextInt(40)); me.interrupt(); });
        try { c.get("/slow/" + tt + "-" + i).requestEntity(String.class); } catch (Throwable e) { interruptedOk.incrementAndGet(); }
        Thread.interrupted();
        String r = check(c, tt + "-" + i);
        if (r == null) ok.incrementAndGet(); else { if (r.startsWith("WRONG")) wrong.incrementAndGet(); else err.incrementAndGet(); System.out.println(r); }
      } })); }
    for (Future<?> f : fs) f.get(180, TimeUnit.SECONDS);
    ex.shutdown();
    return "ok=" + ok + " wrong=" + wrong + " err=" + err + " abortedRequests=" + interruptedOk;
  }

  /** readTimeout shorter than the response time, then reuse. */
  static String timeouts(String base, int threads, int rounds) throws Exception {
    WebClient c = WebClient.builder().baseUri(base).readTimeout(Duration.ofMillis(60)).build();
    WebClient plain = WebClient.builder().baseUri(base).build();
    AtomicInteger wrong = new AtomicInteger(), err = new AtomicInteger(), ok = new AtomicInteger(), timedOut = new AtomicInteger();
    ExecutorService ex = Executors.newFixedThreadPool(threads); List<Future<?>> fs = new ArrayList<>();
    for (int t = 0; t < threads; t++) { int tt = t; fs.add(ex.submit(() -> {
      for (int i = 0; i < rounds; i++) {
        try { c.get("/slow/" + tt + "-" + i).requestEntity(String.class); } catch (Throwable e) { timedOut.incrementAndGet(); }
        String r = check(c, tt + "-" + i);
        if (r == null) ok.incrementAndGet(); else { if (r.startsWith("WRONG")) wrong.incrementAndGet(); else err.incrementAndGet(); System.out.println(r); }
      } })); }
    for (Future<?> f : fs) f.get(180, TimeUnit.SECONDS);
    ex.shutdown();
    return "ok=" + ok + " wrong=" + wrong + " err=" + err + " timedOut=" + timedOut;
  }

  /** Entity never read or only partly read, response closed, connection reused. */
  static String abandoned(WebClient c, int threads, int rounds) throws Exception {
    AtomicInteger wrong = new AtomicInteger(), err = new AtomicInteger(), ok = new AtomicInteger();
    ExecutorService ex = Executors.newFixedThreadPool(threads); List<Future<?>> fs = new ArrayList<>();
    for (int t = 0; t < threads; t++) { int tt = t; fs.add(ex.submit(() -> {
      for (int i = 0; i < rounds; i++) {
        try (Http1ClientResponse resp = (Http1ClientResponse) c.get("/big/" + tt + "-" + i).request()) {
          if (i % 2 == 0) { var in = resp.inputStream(); byte[] b = new byte[1000]; in.readNBytes(b, 0, 1000); }
        } catch (Throwable e) { System.out.println("ERR abandon " + e); }
        String r = check(c, tt + "-" + i);
        if (r == null) ok.incrementAndGet(); else { if (r.startsWith("WRONG")) wrong.incrementAndGet(); else err.incrementAndGet(); System.out.println(r); }
      } })); }
    for (Future<?> f : fs) f.get(180, TimeUnit.SECONDS);
    ex.shutdown();
    return "ok=" + ok + " wrong=" + wrong + " err=" + err;
  }
}
