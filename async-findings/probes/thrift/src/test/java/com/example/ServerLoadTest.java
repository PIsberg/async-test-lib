package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import org.apache.thrift.protocol.TProtocol;
import org.apache.thrift.server.TServer;
import org.apache.thrift.transport.TTransport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers, one connection each per invocation, 20 calls on it, against each server type. Each reply must carry its own sum. */
class ServerLoadTest {
  static final String[] KINDS = {"pool", "selector", "hsha", "nonblocking"};
  static final TServer[] SERVERS = new TServer[KINDS.length];
  static final int[] PORTS = new int[KINDS.length];
  static final AtomicInteger SEQ = new AtomicInteger();

  @BeforeAll
  static void start() throws Exception {
    for (int i = 0; i < KINDS.length; i++) {
      PORTS[i] = Calc.freePort();
      SERVERS[i] = Repro.newServer(KINDS[i], PORTS[i]);
      Repro.serveThread(SERVERS[i]);
      Repro.awaitServing(SERVERS[i]);
    }
  }

  @AfterAll
  static void stop() {
    for (TServer s : SERVERS) s.stop();
  }

  private void body(int k) throws Exception {
    int base = SEQ.getAndIncrement() * 1000;
    try (TTransport t = Repro.newClientTransport(KINDS[k], PORTS[k], 10_000)) {
      TProtocol p = Calc.PROTOCOL.getProtocol(t);
      for (int n = 0; n < 20; n++) {
        assertEquals(base + n + 7, Calc.add(p, base + n, 7));
      }
    }
  }

  @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
  void pool() throws Exception { body(0); }

  @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
  void selector() throws Exception { body(1); }

  @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
  void hsha() throws Exception { body(2); }

  @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
  void nonblocking() throws Exception { body(3); }
}
