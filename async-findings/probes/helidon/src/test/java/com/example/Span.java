package com.example;
import io.helidon.webclient.api.*;
import io.helidon.webclient.http1.Http1ClientResponse;
import io.helidon.webclient.spi.WebClientService;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * A client service, as a tracing or metrics integration would write one: it opens a "span" when the request starts and
 * ends it from request.whenComplete(). Counts spans that were opened and never ended.
 */
final class Span {
  static final AtomicInteger started = new AtomicInteger(), ended = new AtomicInteger(), endedFail = new AtomicInteger();
  static WebClientService service() {
    return (chain, req) -> { started.incrementAndGet();
      req.whenComplete().whenComplete((r, e) -> { ended.incrementAndGet(); if (e != null) endedFail.incrementAndGet(); });
      return chain.proceed(req); };
  }
  static void reset() { started.set(0); ended.set(0); endedFail.set(0); }
  static String leaked(String what) throws Exception { Thread.sleep(500); return what + " started=" + started + " ended=" + ended + " (failed " + endedFail + ") NEVER-ENDED=" + (started.get() - ended.get()); }

  static String scenario(String name, String base, int n) throws Exception {
    reset();
    WebClient c = WebClient.builder().baseUri(base).addService(service()).readTimeout(name.equals("readTimeout") ? Duration.ofMillis(60) : Duration.ofSeconds(30)).build();
    for (int i = 0; i < n; i++) {
      try {
        switch (name) {
          case "normal" -> c.get("/echo/" + i).requestEntity(String.class);
          case "status404" -> c.get("/nope/" + i).request().close();
          case "closedUnread" -> c.get("/big/" + i).request().close();
          case "streamPartial" -> { try (Http1ClientResponse r = (Http1ClientResponse) c.get("/big/" + i).request()) { r.inputStream().readNBytes(100); } }
          case "readTimeout" -> c.get("/slow/" + i).requestEntity(String.class);
          case "interrupt" -> { Thread me = Thread.currentThread(); Thread.startVirtualThread(() -> { Srv.sleep(30); me.interrupt(); }); try { c.get("/slow/" + i).requestEntity(String.class); } finally { Thread.interrupted(); } }
          case "post" -> c.post("/post").submit("x".repeat(100), String.class);
          default -> throw new IllegalArgumentException(name);
        }
      } catch (Throwable e) { }
    }
    return leaked(name);
  }
  static String refused(int n) throws Exception {
    reset();
    WebClient c = WebClient.builder().baseUri("http://localhost:1").addService(service()).build();
    for (int i = 0; i < n; i++) { try { c.get("/x").requestEntity(String.class); } catch (Throwable e) { } }
    return leaked("connectionRefused");
  }
}
