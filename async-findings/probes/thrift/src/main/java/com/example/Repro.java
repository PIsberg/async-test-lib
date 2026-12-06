package com.example;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.thrift.async.AsyncMethodCallback;
import org.apache.thrift.async.TAsyncClientManager;
import org.apache.thrift.protocol.TProtocol;
import org.apache.thrift.server.THsHaServer;
import org.apache.thrift.server.TNonblockingServer;
import org.apache.thrift.server.TServer;
import org.apache.thrift.server.TThreadPoolServer;
import org.apache.thrift.server.TThreadedSelectorServer;
import org.apache.thrift.transport.layered.TFramedTransport;
import org.apache.thrift.transport.TNonblockingServerSocket;
import org.apache.thrift.transport.TNonblockingSocket;
import org.apache.thrift.transport.TServerSocket;
import org.apache.thrift.transport.TSocket;
import org.apache.thrift.transport.TTransport;

/** Agent-free reproductions. java -cp ... com.example.Repro asyncstop|stoplost|serverstop [kind] */
public final class Repro {
  public static TServer newServer(String kind, int port) throws Exception {
    Calc.Processor proc = new Calc.Processor();
    switch (kind) {
      case "pool":
        return new TThreadPoolServer(
            new TThreadPoolServer.Args(new TServerSocket(port)).processor(proc).protocolFactory(Calc.PROTOCOL));
      case "pool-fixed":
        return new FixedPoolServer(
            new TThreadPoolServer.Args(new TServerSocket(port)).processor(proc).protocolFactory(Calc.PROTOCOL));
      case "selector":
        return new TThreadedSelectorServer(
            new TThreadedSelectorServer.Args(new TNonblockingServerSocket(port))
                .processor(proc).protocolFactory(Calc.PROTOCOL).transportFactory(new TFramedTransport.Factory()));
      case "selector-fixed":
        return new FixedSelectorServer(
            new TThreadedSelectorServer.Args(new TNonblockingServerSocket(port))
                .processor(proc).protocolFactory(Calc.PROTOCOL).transportFactory(new TFramedTransport.Factory()));
      case "nonblocking":
        return new TNonblockingServer(
            new TNonblockingServer.Args(new TNonblockingServerSocket(port))
                .processor(proc).protocolFactory(Calc.PROTOCOL).transportFactory(new TFramedTransport.Factory()));
      case "hsha":
        return new THsHaServer(
            new THsHaServer.Args(new TNonblockingServerSocket(port))
                .processor(proc).protocolFactory(Calc.PROTOCOL).transportFactory(new TFramedTransport.Factory()));
      default:
        throw new IllegalArgumentException(kind);
    }
  }

  public static TTransport newClientTransport(String kind, int port, int timeoutMs) throws Exception {
    TSocket s = new TSocket("localhost", port, timeoutMs);
    TTransport t = kind.startsWith("pool") ? s : new TFramedTransport(s);
    t.open();
    return t;
  }

  public static Thread serveThread(TServer s) {
    Thread t = new Thread(s::serve, "serve");
    t.setDaemon(true);
    t.start();
    return t;
  }

  public static void awaitServing(TServer s) throws InterruptedException {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!s.isServing() && System.nanoTime() < end) Thread.sleep(5);
  }

  public static void main(String[] a) throws Exception {
    String what = a.length > 0 ? a[0] : "";
    String kind = a.length > 1 ? a[1] : "pool";
    switch (what) {
      case "asyncstop": asyncStop(); break;
      case "asyncstoprace": asyncStopRace(); break;
      case "stoplost": stopLost(kind); break;
      case "serverstop": serverStop(kind); break;
      case "interruptserve": interruptServe(kind); break;
      default: System.out.println("asyncstop|asyncstoprace|stoplost <kind>|serverstop <kind>");
    }
    System.exit(0);
  }

  /** TAsyncClientManager.stop() with a call in flight: is the callback ever invoked? */
  static void asyncStop() throws Exception {
    int port = Calc.freePort();
    TServer srv = newServer("selector", port);
    serveThread(srv);
    awaitServing(srv);
    Calc.handlerDelayMs = 1500;
    TAsyncClientManager mgr = new TAsyncClientManager();
    Calc.AsyncClient c = new Calc.AsyncClient(mgr, new TNonblockingSocket("localhost", port), 0);
    CountDownLatch done = new CountDownLatch(1);
    AtomicInteger ok = new AtomicInteger(), err = new AtomicInteger();
    c.add(1, 2, new AsyncMethodCallback<Integer>() {
      public void onComplete(Integer r) { ok.incrementAndGet(); done.countDown(); }
      public void onError(Exception e) { err.incrementAndGet(); done.countDown(); }
    });
    Thread.sleep(300);
    mgr.stop();
    boolean fired = done.await(6, TimeUnit.SECONDS);
    System.out.println("asyncstop: callback fired=" + fired + " ok=" + ok + " err=" + err
        + " client.hasError=" + c.hasError() + " managerRunning=" + mgr.isRunning());
    srv.stop();
  }

  /** call() racing stop(): a call that call() accepted must reach onComplete or onError. */
  static void asyncStopRace() throws Exception {
    int port = Calc.freePort();
    TServer srv = newServer("selector", port);
    serveThread(srv);
    awaitServing(srv);
    int rounds = 200, accepted = 0, rejected = 0, lost = 0, completed = 0;
    for (int i = 0; i < rounds; i++) {
      TAsyncClientManager mgr = new TAsyncClientManager();
      Calc.AsyncClient c = new Calc.AsyncClient(mgr, new TNonblockingSocket("localhost", port), 0);
      CountDownLatch done = new CountDownLatch(1);
      Thread stopper = new Thread(mgr::stop);
      stopper.start();
      try {
        c.add(i, i, new AsyncMethodCallback<Integer>() {
          public void onComplete(Integer r) { done.countDown(); }
          public void onError(Exception e) { done.countDown(); }
        });
        accepted++;
        if (done.await(1, TimeUnit.SECONDS)) completed++; else lost++;
      } catch (Exception e) {
        rejected++;
      }
      stopper.join();
    }
    System.out.println("asyncstoprace: rounds=" + rounds + " accepted=" + accepted + " rejected=" + rejected
        + " completed=" + completed + " lost(callback never fired in 1s)=" + lost);
    srv.stop();
  }

  /** stop() issued right after serve() was started, before the server is serving. */
  static void stopLost(String kind) throws Exception {
    int rounds = Integer.getInteger("rounds", 40), stuck = 0;
    List<TServer> leaked = new ArrayList<>();
    for (int i = 0; i < rounds; i++) {
      TServer srv = newServer(kind, Calc.freePort());
      Thread t = serveThread(srv);
      srv.stop();
      t.join(2000);
      if (t.isAlive()) { stuck++; leaked.add(srv); }
    }
    System.out.println("stoplost " + kind + ": rounds=" + rounds + " serve() still running 2s after stop()=" + stuck);
    for (TServer s : leaked) s.stop();
  }

  /** Interrupt the thread that runs serve(): does the server stop cleanly, or is it left half running? */
  static void interruptServe(String kind) throws Exception {
    int port = Calc.freePort();
    TServer srv = newServer(kind, port);
    Thread st = serveThread(srv);
    awaitServing(srv);
    TTransport tr = newClientTransport(kind, port, 3000);
    TProtocol p = Calc.PROTOCOL.getProtocol(tr);
    int before = Calc.add(p, 1, 1);
    st.interrupt();
    st.join(5000);
    Thread.sleep(300);
    String after;
    try {
      after = "answered " + Calc.add(p, 20, 22);
    } catch (Exception e) {
      after = "failed " + e.getClass().getSimpleName();
    }
    String conn;
    try (TTransport t2 = newClientTransport(kind, port, 1000)) {
      conn = "new connection answered " + Calc.add(Calc.PROTOCOL.getProtocol(t2), 3, 4);
    } catch (Exception e) {
      conn = "new connection refused/failed (" + e.getClass().getSimpleName() + ")";
    }
    int serverThreads = 0;
    StringBuilder names = new StringBuilder();
    for (Thread t : Thread.getAllStackTraces().keySet()) {
      String n = t.getName();
      if (t.isAlive() && (n.contains("Selector") || n.contains("Accept") || n.contains("Invoker") || n.contains("thrift") || n.startsWith("Thread-"))) { serverThreads++; names.append(n).append(','); }
    }
    System.out.println("interruptserve " + kind + ": serve() returned=" + !st.isAlive() + " isServing=" + srv.isServing()
        + "; existing connection after interrupt: " + after + "; " + conn + "; live server threads=" + serverThreads + " " + names);
    srv.stop();
  }

  /** stop() while clients loop requests: does serve() return, and does every client get an answer or an error? */
  static void serverStop(String kind) throws Exception {
    int port = Calc.freePort();
    TServer srv = newServer(kind, port);
    Thread st = serveThread(srv);
    awaitServing(srv);
    int clients = 8;
    AtomicInteger okCalls = new AtomicInteger(), errCalls = new AtomicInteger(), timeouts = new AtomicInteger(), wrong = new AtomicInteger();
    List<Thread> ts = new ArrayList<>();
    for (int i = 0; i < clients; i++) {
      final int id = i;
      Thread t = new Thread(() -> {
        try (TTransport tr = newClientTransport(kind, port, 3000)) {
          TProtocol p = Calc.PROTOCOL.getProtocol(tr);
          for (int n = 0; n < 1_000_000; n++) {
            int r = Calc.add(p, id, n);
            if (r != id + n) wrong.incrementAndGet(); else okCalls.incrementAndGet();
          }
        } catch (Exception e) {
          boolean to = String.valueOf(e).contains("timed out") || String.valueOf(e.getCause()).contains("timed out");
          if (to) timeouts.incrementAndGet(); else errCalls.incrementAndGet();
        }
      });
      t.start();
      ts.add(t);
    }
    Thread.sleep(500);
    long t0 = System.nanoTime();
    srv.stop();
    st.join(15000);
    long serveMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
    for (Thread t : ts) t.join(8000);
    int alive = 0;
    for (Thread t : ts) if (t.isAlive()) alive++;
    System.out.println("serverstop " + kind + ": serve() returned=" + !st.isAlive() + " after " + serveMs + " ms; ok=" + okCalls
        + " wrong=" + wrong + " clientsEndedWithError=" + errCalls + " clientsEndedWithSocketTimeout=" + timeouts + " clientsStillBlocked=" + alive);
  }
}
