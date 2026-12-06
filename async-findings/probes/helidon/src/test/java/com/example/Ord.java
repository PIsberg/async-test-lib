package com.example;
import io.helidon.config.*;
import java.nio.file.*;
import java.util.concurrent.atomic.*;

/** Order of onChange deliveries: does the listener end on the last value written? */
final class Ord {
  static String run(int writes, int workMs) throws Exception {
    Path dir = Files.createTempDirectory("hord"); Path f = dir.resolve("app.properties"); Cfg.write(f, 0);
    Config cfg = Lst.open(f);
    AtomicInteger last = new AtomicInteger(-1), events = new AtomicInteger(), backwards = new AtomicInteger();
    cfg.get("pair").onChange(c -> { int a = c.get("a").asInt().orElse(-1); events.incrementAndGet(); Srv.sleep(workMs); int prev = last.getAndSet(a); if (a < prev) backwards.incrementAndGet(); });
    for (int i = 1; i <= writes; i++) { Cfg.write(f, i); Thread.sleep(2); }
    Thread.sleep(1500);
    return "writes=" + writes + " events=" + events + " backwards=" + backwards + " listenerEndedOn=" + last + " lastWritten=" + writes + (last.get() == writes ? " OK" : " STALE");
  }
}
