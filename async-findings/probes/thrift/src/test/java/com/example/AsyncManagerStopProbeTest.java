package com.example;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.thrift.async.AsyncMethodCallback;
import org.apache.thrift.async.TAsyncClientManager;
import org.apache.thrift.server.TServer;
import org.apache.thrift.transport.TNonblockingSocket;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * A call that TAsyncClientManager.call() accepted must end in onComplete or onError, even when the manager's stop()
 * races it. 4 threads, 25 rounds, each body with its own manager and a server that answers.
 */
class AsyncManagerStopProbeTest {
  static TServer server;
  static int port;

  @BeforeAll
  static void start() throws Exception {
    port = Calc.freePort();
    server = Repro.newServer("selector", port);
    Repro.serveThread(server);
    Repro.awaitServing(server);
  }

  @AfterAll
  static void stop() {
    server.stop();
  }

  /** A call that TAsyncClientManager.call() accepted must end in onComplete or onError, even when stop() races it. */
  @AsyncTest(threads = 4, invocations = 25, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
  void asyncCallAcceptedBeforeStopGetsACallback() throws Exception {
    TAsyncClientManager mgr = new TAsyncClientManager();
    Calc.AsyncClient c = new Calc.AsyncClient(mgr, new TNonblockingSocket("localhost", port), 0);
    CountDownLatch done = new CountDownLatch(1);
    boolean accepted;
    try {
      c.add(1, 2, new AsyncMethodCallback<Integer>() {
        public void onComplete(Integer r) { done.countDown(); }
        public void onError(Exception e) { done.countDown(); }
      });
      accepted = true;
    } catch (Exception e) {
      accepted = false;
    } finally {
      mgr.stop();
    }
    if (accepted) {
      ACCEPTED.incrementAndGet();
      if (!done.await(2, TimeUnit.SECONDS)) {
        LOST.incrementAndGet();
      }
    }
  }

  static final java.util.concurrent.atomic.AtomicInteger ACCEPTED = new java.util.concurrent.atomic.AtomicInteger(), LOST = new java.util.concurrent.atomic.AtomicInteger();

  @AfterAll
  static void report() {
    System.out.println("RESULT calls accepted by call()=" + ACCEPTED + " that never got onComplete or onError=" + LOST);
    org.junit.jupiter.api.Assertions.assertEquals(0, LOST.get(), "accepted calls that never got a callback after stop()");
  }

}
