package com.example;

import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import opennlp.tools.sentdetect.SentenceDetectorME;

/**
 * Agent-free repro for DownloadUtil.downloadModel (reached by new SentenceDetectorME("en")): the model is
 * written in place to its final name, then checksummed. Two scenarios against a local HTTP server that stands in
 * for dlcdn.apache.org (OPENNLP_DOWNLOAD_BASE_URL):
 *   concurrent: two callers; the second sees the half-written file and fails the checksum.
 *   truncated : one download is cut mid-stream; every later call fails the checksum until the file is deleted.
 * With -Dpatched=true the server is the same but the repro only reports; the patch lives in the report.
 */
public final class DownloadRace {
  static final String NAME = "opennlp-en-ud-ewt-sentence-1.3-2.5.4.bin";
  static volatile boolean cut;          // abort the next model transfer after 5 KB
  static volatile int delayMs = 20;     // pause per 1 KB chunk
  static final AtomicBoolean served = new AtomicBoolean();

  public static void main(String[] args) throws Exception {
    String mode = args.length > 0 ? args[0] : "concurrent";
    byte[] model;
    try (InputStream in = DownloadRace.class.getClassLoader().getResourceAsStream(NAME)) { model = in.readAllBytes(); }
    String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512").digest(model));
    HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    srv.setExecutor(Executors.newCachedThreadPool());
    srv.createContext("/opennlp/models/ud-models-1.3/", ex -> {
      String p = ex.getRequestURI().getPath();
      if (p.endsWith("/")) {
        byte[] b = ("<html><a href=\"" + NAME + "\">" + NAME + "</a></html>").getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(200, b.length); ex.getResponseBody().write(b); ex.close();
      } else if (p.endsWith(".sha512")) {
        byte[] b = (sha + "  " + NAME + "\n").getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(200, b.length); ex.getResponseBody().write(b); ex.close();
      } else {
        ex.sendResponseHeaders(200, model.length);
        OutputStream o = ex.getResponseBody();
        try {
          for (int i = 0; i < model.length; i += 1024) {
            o.write(model, i, Math.min(1024, model.length - i)); o.flush();
            if (cut && i >= 5 * 1024) { try { ex.close(); } catch (RuntimeException e) { /* fewer bytes than announced */ } return; } // drop the connection without finishing
            Thread.sleep(delayMs);
          }
        } catch (IOException | InterruptedException e) { /* client went away */ }
        ex.close();
      }
    });
    srv.start();
    Path home = Files.createTempDirectory("onlp-home");
    System.setProperty("OPENNLP_DOWNLOAD_BASE_URL", "http://127.0.0.1:" + srv.getAddress().getPort() + "/opennlp/");
    System.setProperty("OPENNLP_DOWNLOAD_HOME", home.toString());
    try {
      if (mode.equals("concurrent")) {
        CyclicBarrier go = new CyclicBarrier(2);
        ExecutorService ex = Executors.newFixedThreadPool(2);
        List<Future<String>> fs = new ArrayList<>();
        for (int t = 0; t < 2; t++) {
          final int id = t;
          fs.add(ex.submit(() -> {
            go.await();
            Thread.sleep(id * 150L);   // the second caller arrives while the first is mid-download
            try { new SentenceDetectorME("en"); return "ok"; } catch (Throwable e) { return e.toString(); }
          }));
        }
        for (int t = 0; t < 2; t++) System.out.println("caller " + t + ": " + fs.get(t).get());
        ex.shutdown();
      } else {
        cut = true;
        try { new SentenceDetectorME("en"); System.out.println("cut download: ok"); }
        catch (Throwable e) { System.out.println("cut download: " + e); }
        cut = false;
        for (int i = 0; i < 3; i++) {
          try { new SentenceDetectorME("en"); System.out.println("retry " + i + " against a healthy server: ok"); }
          catch (Throwable e) { System.out.println("retry " + i + " against a healthy server: " + e); }
        }
      }
      try (var s = Files.list(home.resolve(".opennlp"))) { s.forEach(f -> System.out.println("  on disk: " + f.getFileName() + " " + f.toFile().length())); }
    } finally { srv.stop(0); }
    System.exit(0);
  }
}
