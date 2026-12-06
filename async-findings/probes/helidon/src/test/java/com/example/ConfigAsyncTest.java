package com.example;
import io.helidon.config.Config;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;

/** Sixteen workers register onChange listeners on one Helidon Config; after the run the file changes once and the listeners called are counted. */
class ConfigAsyncTest {
  static Path f; static Config cfg;
  static final AtomicInteger registered = new AtomicInteger(), called = new AtomicInteger();
  @BeforeAll static void start() throws Exception { f = Files.createTempDirectory("hca").resolve("app.properties"); Cfg.write(f, 0); cfg = Lst.open(f); }

  @AsyncTest(threads = 16, invocations = 200, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
  void register() { cfg.get("pair").onChange(c -> called.incrementAndGet()); registered.incrementAndGet(); }

  @AfterAll static void report() throws Exception {
    Cfg.write(f, 1);
    for (int w = 0; w < 100 && called.get() < registered.get(); w++) Thread.sleep(20);
    Thread.sleep(200);
    System.out.println("RESULT config registered=" + registered + " called=" + called + " lost=" + (registered.get() - called.get()));
  }
}
