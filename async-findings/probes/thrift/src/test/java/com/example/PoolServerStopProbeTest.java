package com.example;

import static org.junit.jupiter.api.Assertions.assertFalse;

import org.apache.thrift.server.TServer;
import se.deversity.asynctest.AsyncTest;

/**
 * TThreadPoolServer: a stop() that arrives right after serve() was started, before the server is serving, must still
 * make serve() return. On a release that forgets it, the serve thread spins in accept() until the JVM exits.
 */
class PoolServerStopProbeTest {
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
