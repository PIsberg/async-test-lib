package com.example;
import io.helidon.common.context.Context;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/** Shared Helidon Context registry under concurrent register/get/unregister, and the supplier that registers into its own context. */
class CtxAsyncTest {
  static final Context shared = Context.create();
  static final AtomicInteger seq = new AtomicInteger(), nulls = new AtomicInteger();
  static { shared.register(new Ctx.Foo("seed")); }

  @AsyncTest(threads = 8, invocations = 2000, detectAll = true, timeoutMs = 120_000)
  void churn() {
    Ctx.Foo mine = new Ctx.Foo("t" + seq.getAndIncrement());
    shared.register(mine);
    if (shared.get(Ctx.Foo.class).isEmpty()) nulls.incrementAndGet();
    shared.unregister(mine);
    shared.register(new Ctx.Foo("seed"));
  }

  /** Each round a fresh context whose supplier registers into it: the hang. A bounded wait keeps the run finite. */
  @AsyncTest(threads = 2, invocations = 3, detectAll = true, timeoutMs = 30_000, useVirtualThreads = false)
  void supplierRegisters() throws Exception {
    Context ctx = Context.create();
    ctx.supply(Ctx.Foo.class, () -> { ctx.register(new Ctx.Bar("b")); return new Ctx.Foo("f"); });
    Thread t = new Thread(() -> ctx.get(Ctx.Foo.class)); t.setDaemon(true); t.start();
    t.join(3000);
    if (t.isAlive()) { hung.incrementAndGet(); }
  }
  static final AtomicInteger hung = new AtomicInteger();
  @AfterAll static void report() { System.out.println("RESULT churn nulls=" + nulls + " supplierHung=" + hung); }
}
