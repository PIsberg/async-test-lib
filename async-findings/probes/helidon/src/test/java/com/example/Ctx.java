package com.example;
import io.helidon.common.context.Context;
import io.helidon.common.context.Contexts;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Context registry probes. */
final class Ctx {
  record Foo(String v) {}
  record Bar(String v) {}
  /** Supplier that registers a second value into the context it is supplied from. true when it completed in time. */
  static boolean supplierRegistersSibling(long timeoutMs) throws Exception {
    Context ctx = Context.create();
    ctx.supply(Foo.class, () -> { ctx.register(new Bar("b")); return new Foo("f"); });
    ExecutorService ex = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "supplier-reg"); t.setDaemon(true); return t; });
    Future<Object> f = ex.submit(() -> ctx.get(Foo.class).orElseThrow());
    try { f.get(timeoutMs, TimeUnit.MILLISECONDS); return true; }
    catch (TimeoutException e) { System.out.println("HUNG: Context.get(Foo) with a supplier that registers into the same context; thread state=" + stateOf("supplier-reg")); return false; }
    finally { ex.shutdownNow(); }
  }
  static Thread.State stateOf(String name) { for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().equals(name)) return t.getState(); return null; }

  /** One supplier that blocks; a concurrent register on the same context waits for it. Returns ms the register waited. */
  static long registerBlockedBySupplier() throws Exception {
    Context ctx = Context.create();
    CountDownLatch inSupplier = new CountDownLatch(1);
    ctx.supply(Foo.class, () -> { inSupplier.countDown(); Srv.sleep(1000); return new Foo("f"); });
    Thread g = new Thread(() -> ctx.get(Foo.class)); g.start();
    inSupplier.await();
    long t0 = System.nanoTime(); ctx.register(new Bar("x")); long ms = (System.nanoTime() - t0) / 1_000_000;
    g.join(); return ms;
  }

  /** Concurrent register/unregister/get of the same type: get must return a value that was registered, never null after the first register. */
  static String churn(int threads, int iters) throws Exception {
    Context ctx = Context.create();
    ctx.register(new Foo("seed"));
    AtomicInteger nulls = new AtomicInteger(), bad = new AtomicInteger();
    ExecutorService ex = Executors.newFixedThreadPool(threads); java.util.List<Future<?>> fs = new java.util.ArrayList<>();
    for (int t = 0; t < threads; t++) { int tt = t; fs.add(ex.submit(() -> { for (int i = 0; i < iters; i++) {
      Foo f = new Foo(tt + "-" + i);
      ctx.register(f);                       // replaces the earlier Foo
      Foo g = ctx.get(Foo.class).orElse(null);
      if (g == null) nulls.incrementAndGet();
      else if (!g.v().equals("seed") && !g.v().matches("\\d+-\\d+")) bad.incrementAndGet();
    } })); }
    for (Future<?> f : fs) f.get(60, TimeUnit.SECONDS); ex.shutdown();
    return "nulls=" + nulls + " bad=" + bad;
  }

  /** Request-scoped context: each request registers its own id, yields, and must read back its own id. */
  static String requestIsolation(int threads, int iters) throws Exception {
    AtomicInteger bad = new AtomicInteger(), ok = new AtomicInteger();
    ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor(); java.util.List<Future<?>> fs = new java.util.ArrayList<>();
    for (int t = 0; t < threads; t++) { int tt = t; fs.add(ex.submit(() -> { for (int i = 0; i < iters; i++) {
      String id = tt + "-" + i; Context c = Context.builder().id("req-" + id).build(); c.register(id);
      Contexts.runInContext(c, () -> { Thread.yield(); Context cur = Contexts.context().orElseThrow();
        String back = cur.get(String.class).orElse(null);
        if (id.equals(back) && cur.id().equals("req-" + id)) ok.incrementAndGet(); else bad.incrementAndGet(); });
    } })); }
    for (Future<?> f : fs) f.get(60, TimeUnit.SECONDS); ex.shutdown();
    return "ok=" + ok + " bad=" + bad;
  }
}
