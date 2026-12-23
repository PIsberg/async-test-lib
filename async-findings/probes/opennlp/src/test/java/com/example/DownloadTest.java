package com.example;

import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import opennlp.tools.sentdetect.SentenceDetectorME;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Two workers per round ask for the same model by language; a local server stands in for dlcdn.apache.org and sends it slowly. */
class DownloadTest {
  static HttpServer srv; static Path base;
  static final AtomicInteger seq = new AtomicInteger(), ok = new AtomicInteger(), failed = new AtomicInteger();
  static volatile String firstFailure;

  @BeforeAll
  static void start() throws Exception {
    final String name = DownloadRace.NAME;
    byte[] model;
    try (InputStream in = DownloadTest.class.getClassLoader().getResourceAsStream(name)) { model = in.readAllBytes(); }
    String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512").digest(model));
    srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    srv.setExecutor(Executors.newCachedThreadPool());
    srv.createContext("/opennlp/models/ud-models-1.3/", ex -> {
      String p = ex.getRequestURI().getPath();
      byte[] b = null;
      if (p.endsWith("/")) b = ("<html><a href=\"" + name + "\">" + name + "</a></html>").getBytes(StandardCharsets.UTF_8);
      else if (p.endsWith(".sha512")) b = (sha + "  " + name + "\n").getBytes(StandardCharsets.UTF_8);
      if (b != null) { ex.sendResponseHeaders(200, b.length); ex.getResponseBody().write(b); ex.close(); return; }
      ex.sendResponseHeaders(200, model.length);
      OutputStream o = ex.getResponseBody();
      try { for (int i = 0; i < model.length; i += 2048) { o.write(model, i, Math.min(2048, model.length - i)); o.flush(); Thread.sleep(10); } }
      catch (IOException | InterruptedException e) { /* client went away */ }
      ex.close();
    });
    srv.start();
    base = Files.createTempDirectory("onlp-home");
    System.setProperty("OPENNLP_DOWNLOAD_BASE_URL", "http://127.0.0.1:" + srv.getAddress().getPort() + "/opennlp/");
  }

  @AsyncTest(threads = 2, invocations = 12, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
  void bothAskForTheModel() {
    // one fresh download folder per pair of calls (the counter hands the two workers of a round adjacent numbers)
    int r = seq.getAndIncrement();
    System.setProperty("OPENNLP_DOWNLOAD_HOME", base.resolve("h" + (r / 2)).toString());
    try { new SentenceDetectorME("en"); ok.incrementAndGet(); }
    catch (Throwable e) { failed.incrementAndGet(); if (firstFailure == null) firstFailure = String.valueOf(e); }
  }

  @AfterAll
  static void report() {
    srv.stop(0);
    System.out.println("RESULT ok=" + ok + " failed=" + failed + " first=" + firstFailure);
    assertEquals(0, failed.get(), "callers that asked for the model and failed");
  }
}
