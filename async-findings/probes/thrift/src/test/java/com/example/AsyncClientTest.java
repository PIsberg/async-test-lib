package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.thrift.async.AsyncMethodCallback;
import org.apache.thrift.async.TAsyncClientManager;
import org.apache.thrift.server.TServer;
import org.apache.thrift.transport.TNonblockingSocket;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** One shared TAsyncClientManager, a fresh async client per body execution; each callback must carry its own sum. */
class AsyncClientTest {
  static TServer server;
  static int port;
  static TAsyncClientManager manager;
  static final AtomicInteger SEQ = new AtomicInteger();

  @BeforeAll
  static void start() throws Exception {
    port = Calc.freePort();
    server = Repro.newServer("selector", port);
    Repro.serveThread(server);
    Repro.awaitServing(server);
    manager = new TAsyncClientManager();
  }

  @AfterAll
  static void stop() {
    manager.stop();
    server.stop();
  }

  @AsyncTest(threads = 8, invocations = 200, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
  void sharedManager() throws Exception {
    int a = SEQ.getAndIncrement();
    Calc.AsyncClient c = new Calc.AsyncClient(manager, new TNonblockingSocket("localhost", port), 5000);
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Object> res = new AtomicReference<>();
    c.add(a, 5, new AsyncMethodCallback<Integer>() {
      public void onComplete(Integer r) { res.set(r); done.countDown(); }
      public void onError(Exception e) { res.set(e); done.countDown(); }
    });
    assertEquals(true, done.await(10, TimeUnit.SECONDS), "callback never fired");
    assertEquals(a + 5, res.get());
  }
}
