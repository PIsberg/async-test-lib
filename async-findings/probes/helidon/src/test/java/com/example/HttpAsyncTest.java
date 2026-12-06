package com.example;
import io.helidon.webclient.api.WebClient;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;

/** Eight workers share one Helidon WebClient against a local WebServer; every reply must carry its own id. */
class HttpAsyncTest {
  static Srv srv; static WebClient client;
  static final AtomicInteger seq = new AtomicInteger();
  static final AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong(), intr = new AtomicLong();
  @BeforeAll static void start() { srv = new Srv(); client = srv.client(); }

  @AsyncTest(threads = 8, invocations = 250, detectAll = true, timeoutMs = 200_000, useVirtualThreads = false)
  void echo() {
    String id = "r" + seq.getAndIncrement();
    try { String b = client.get("/echo/" + id).requestEntity(String.class);
      if (b.equals("echo:" + id)) ok.incrementAndGet(); else wrong.incrementAndGet();
    } catch (Throwable e) { failed.incrementAndGet(); }
  }

  /** The caller is interrupted while the request is in flight. */
  @AsyncTest(threads = 8, invocations = 25, detectAll = true, timeoutMs = 200_000, useVirtualThreads = false)
  void interruptedRequest() {
    Thread me = Thread.currentThread();
    Thread.startVirtualThread(() -> { Srv.sleep(20); me.interrupt(); });
    try { client.get("/slow/x").requestEntity(String.class); } catch (Throwable e) { intr.incrementAndGet(); }
    Thread.interrupted();
    String id = "i" + seq.getAndIncrement();
    try { String b = client.get("/echo/" + id).requestEntity(String.class);
      if (b.equals("echo:" + id)) ok.incrementAndGet(); else wrong.incrementAndGet();
    } catch (Throwable e) { failed.incrementAndGet(); }
  }
  @AfterAll static void report() { srv.close(); System.out.println("RESULT http right=" + ok + " wrong=" + wrong + " failed=" + failed + " interrupted=" + intr); }
}
