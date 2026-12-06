package com.example;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
 * The two confirmed defects, asserted as the correct behaviour, so both FAIL on libthrift 0.25.0.
 * A failure here is the finding, not a broken probe. Run alone: mvn -B test -Dtest=DefectsTest
 */
class DefectsTest {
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
      assertTrue(done.await(2, TimeUnit.SECONDS), "accepted call never got onComplete or onError after stop()");
    }
  }

  /** stop() right after serve() was started must make serve() return. */
  @AsyncTest(threads = 2, invocations = 3, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
  void poolServerStopBeforeServingIsHonoured() throws Exception {
    TServer s = Repro.newServer("pool", Calc.freePort());
    Thread t = Repro.serveThread(s);
    s.stop();
    t.join(2000);
    boolean alive = t.isAlive();
    if (alive) {
      // the thread spins on accept(); nothing can end it, so leave the JVM to the surefire exit
      System.out.println("DEFECT serve() still running 2 s after stop()");
    }
    assertFalse(alive, "serve() did not return after stop()");
  }
}
