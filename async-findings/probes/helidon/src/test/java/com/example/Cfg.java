package com.example;
import io.helidon.config.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Config reload from a polled file under concurrent readers. */
final class Cfg {
  static String reload(int readers, int writes) throws Exception {
    Path dir = Files.createTempDirectory("hcfg"); Path f = dir.resolve("app.properties");
    write(f, 0);
    Config cfg = Config.builder().sources(ConfigSources.file(f).pollingStrategy(PollingStrategies.regular(Duration.ofMillis(10))).build()).build();
    AtomicInteger torn = new AtomicInteger(), reads = new AtomicInteger(), errs = new AtomicInteger(), lastSeen = new AtomicInteger(-1), events = new AtomicInteger();
    AtomicInteger backwards = new AtomicInteger(), lastEvent = new AtomicInteger(-1);
    cfg.get("pair").onChange(c -> { int a = c.get("a").asInt().orElse(-1); events.incrementAndGet(); int prev = lastEvent.getAndSet(a); if (a < prev) backwards.incrementAndGet(); });
    AtomicBoolean stop = new AtomicBoolean();
    ExecutorService ex = Executors.newFixedThreadPool(readers);
    for (int r = 0; r < readers; r++) ex.submit(() -> { while (!stop.get()) { try {
      Config pair = cfg.get("pair"); int a = pair.get("a").asInt().get(); int b = pair.get("b").asInt().get();
      reads.incrementAndGet(); if (a != b) { torn.incrementAndGet(); }
    } catch (Throwable e) { errs.incrementAndGet(); } } });
    for (int i = 1; i <= writes; i++) { write(f, i); Thread.sleep(15); }
    Thread.sleep(500);
    int finalSeen = cfg.get("pair.a").asInt().orElse(-1);
    stop.set(true); ex.shutdown(); ex.awaitTermination(10, TimeUnit.SECONDS);
    return "reads=" + reads + " torn=" + torn + " errs=" + errs + " events=" + events + " eventsBackwards=" + backwards + " lastEvent=" + lastEvent + " final=" + finalSeen + " expectedFinal=" + writes;
  }
  static void write(Path f, int n) throws Exception {
    Path tmp = f.resolveSibling("app.tmp"); Files.writeString(tmp, "pair.a=" + n + "\npair.b=" + n + "\n");
    for (int k = 0; ; k++) { try { Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); return; } catch (java.nio.file.FileSystemException e) { if (k > 200) throw e; Thread.sleep(5); } }  // Windows: the poller may hold the target open
  }
}
