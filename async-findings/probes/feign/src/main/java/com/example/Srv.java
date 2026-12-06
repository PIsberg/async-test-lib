package com.example;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** Embedded echo server: /echo/{id}?q=..  replies "id|q|X-Id|body"; /flaky/{id} answers 503 for the first n hits per id. */
public final class Srv implements AutoCloseable {
  public final HttpServer http;
  public final AtomicInteger hits = new AtomicInteger();
  public final java.util.concurrent.ConcurrentHashMap<String, AtomicInteger> perId = new java.util.concurrent.ConcurrentHashMap<>();
  public volatile int failFirst = 2;

  public Srv() throws IOException {
    http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 512);
    http.setExecutor(Executors.newFixedThreadPool(32));
    http.createContext("/", ex -> {
      hits.incrementAndGet();
      String path = ex.getRequestURI().getPath();
      String q = ex.getRequestURI().getRawQuery();
      String xid = ex.getRequestHeaders().getFirst("X-Id");
      byte[] body = ex.getRequestBody().readAllBytes();
      if (path.startsWith("/flaky/")) {
        int n = perId.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
        if (n <= failFirst) {
          ex.sendResponseHeaders(503, -1);
          ex.close();
          return;
        }
      }
      byte[] out = (path + "|" + q + "|" + xid + "|" + new String(body, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
      ex.sendResponseHeaders(200, out.length);
      ex.getResponseBody().write(out);
      ex.close();
    });
    http.start();
  }

  public String url() { return "http://127.0.0.1:" + http.getAddress().getPort(); }

  @Override public void close() { http.stop(0); ((java.util.concurrent.ExecutorService) http.getExecutor()).shutdownNow(); }
}
