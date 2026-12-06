package com.example;
import io.helidon.config.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Config.onChange registration from many threads, and registration while changes are being delivered. */
final class Lst {
  static Config open(Path f) {
    return Config.builder().sources(ConfigSources.file(f).pollingStrategy(PollingStrategies.regular(Duration.ofMillis(5))).build()).build();
  }
  /** Register threads x per listeners at once, then change the file once: how many were called? */
  static String register(int threads, int per) throws Exception {
    Path dir = Files.createTempDirectory("hlst"); Path f = dir.resolve("app.properties"); Cfg.write(f, 0);
    Config cfg = open(f);
    AtomicInteger called = new AtomicInteger();
    CountDownLatch go = new CountDownLatch(1); ExecutorService ex = Executors.newFixedThreadPool(threads);
    for (int t = 0; t < threads; t++) ex.submit(() -> { try { go.await(); } catch (Exception e) {} for (int i = 0; i < per; i++) cfg.get("pair").onChange(c -> called.incrementAndGet()); });
    go.countDown(); ex.shutdown(); ex.awaitTermination(30, TimeUnit.SECONDS);
    Cfg.write(f, 1);
    for (int w = 0; w < 100 && called.get() < threads * per; w++) Thread.sleep(20);
    Thread.sleep(200);
    return "registered=" + threads * per + " called=" + called + " lost=" + (threads * per - called.get());
  }
  /** Change the file continuously while a thread keeps registering: uncaught exceptions on the config-changes threads, and listeners that missed the last event. */
  static String registerWhileFiring(int regs) throws Exception {
    Path dir = Files.createTempDirectory("hlst"); Path f = dir.resolve("app.properties"); Cfg.write(f, 0);
    Config cfg = open(f);
    AtomicInteger uncaught = new AtomicInteger(); StringBuilder first = new StringBuilder();
    Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
    Thread.setDefaultUncaughtExceptionHandler((th, e) -> { if (th.getName().contains("config")) { if (uncaught.getAndIncrement() == 0) first.append(e); } });
    AtomicBoolean stop = new AtomicBoolean();
    Thread w = new Thread(() -> { try { for (int i = 1; !stop.get(); i++) { Cfg.write(f, i); Thread.sleep(3); } } catch (Exception e) {} }); w.start();
    AtomicInteger regd = new AtomicInteger(), fired = new AtomicInteger();
    for (int i = 0; i < regs; i++) { cfg.get("pair").onChange(c -> fired.incrementAndGet()); regd.incrementAndGet(); Thread.sleep(1); }
    stop.set(true); w.join(); Thread.sleep(300);
    Thread.setDefaultUncaughtExceptionHandler(old);
    return "registered=" + regd + " fired=" + fired + " uncaughtOnConfigThreads=" + uncaught + " first=" + first;
  }
}
