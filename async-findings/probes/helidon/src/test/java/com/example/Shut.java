package com.example;
import io.helidon.webclient.api.*;
import io.helidon.webserver.WebServer;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Server stop while requests are in flight. */
final class Shut {
  static String run(int threads, boolean concurrentStops) throws Exception {
    Srv s = new Srv(); WebClient c = s.client();
    AtomicInteger ok = new AtomicInteger(), bad = new AtomicInteger(), err = new AtomicInteger(), done = new AtomicInteger();
    AtomicBoolean stopped = new AtomicBoolean();
    ExecutorService ex = Executors.newFixedThreadPool(threads); List<Future<?>> fs = new ArrayList<>();
    for (int t = 0; t < threads; t++) { int tt = t; fs.add(ex.submit(() -> {
      for (int i = 0; i < 100000 && !stopped.get(); i++) { String id = tt + "-" + i;
        try { String b = c.get(i % 3 == 0 ? "/big/" + id : "/slow/" + id).requestEntity(String.class);
          boolean good = i % 3 == 0 ? b.equals((id + ";").repeat(200_000)) : b.equals("slow:" + id);
          if (good) ok.incrementAndGet(); else { bad.incrementAndGet(); System.out.println("BAD body len=" + b.length() + " for " + id); }
        } catch (Throwable e) { err.incrementAndGet(); }
      } done.incrementAndGet(); })); }
    Thread.sleep(400);
    long t0 = System.nanoTime();
    Thread[] st = new Thread[concurrentStops ? 4 : 1];
    for (int i = 0; i < st.length; i++) { st[i] = new Thread(() -> { try { s.server.stop(); } catch (Throwable e) { System.out.println("STOP threw " + e); } }); st[i].start(); }
    for (Thread x : st) x.join(30000);
    long stopMs = (System.nanoTime() - t0) / 1_000_000;
    boolean alive = false; for (Thread x : st) alive |= x.isAlive();
    stopped.set(true);
    for (Future<?> f : fs) { try { f.get(30, TimeUnit.SECONDS); } catch (TimeoutException e) { System.out.println("CLIENT HUNG"); } }
    ex.shutdownNow();
    return "ok=" + ok + " bad=" + bad + " err=" + err + " clientsDone=" + done + "/" + threads + " stopMs=" + stopMs + " stopHung=" + alive + " running=" + s.server.isRunning();
  }
  static String restart(int cycles) throws Exception {
    int fail = 0;
    for (int i = 0; i < cycles; i++) {
      WebServer w = WebServer.builder().port(0).routing(r -> r.get("/x", (q, p) -> p.send("x"))).build().start();
      WebClient c = WebClient.builder().baseUri("http://localhost:" + w.port()).build();
      Thread[] ts = new Thread[4];
      for (int k = 0; k < ts.length; k++) { ts[k] = Thread.ofVirtual().start(() -> { for (int j = 0; j < 20; j++) { try { c.get("/x").requestEntity(String.class); } catch (Throwable e) { } } }); }
      w.stop();
      for (Thread t : ts) t.join(20000);
      for (Thread t : ts) if (t.isAlive()) { fail++; System.out.println("HUNG client in cycle " + i); }
    }
    return "cycles=" + cycles + " hung=" + fail;
  }
}
