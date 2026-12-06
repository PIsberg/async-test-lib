package com.example;
import io.helidon.webserver.WebServer;
import io.helidon.webclient.api.WebClient;
import java.util.concurrent.ThreadLocalRandom;

/** Local Helidon server with echo, slow, big and SSE routes. */
final class Srv implements AutoCloseable {
  final WebServer server;
  Srv() {
    server = WebServer.builder().port(0).routing(r -> r
      .get("/echo/{id}", (q, p) -> {
        sleep(ThreadLocalRandom.current().nextInt(3));
        p.send("echo:" + q.path().pathParameters().get("id"));
      })
      .post("/post", (q, p) -> p.send("post:" + q.content().as(String.class)))
      .get("/slow/{id}", (q, p) -> { sleep(300); p.send("slow:" + q.path().pathParameters().get("id")); })
      .get("/sse/{id}", (q, p) -> { String id = q.path().pathParameters().get("id");
        try (io.helidon.webserver.sse.SseSink sink = p.sink(io.helidon.webserver.sse.SseSink.TYPE)) {
          for (int i = 0; i < 40; i++) { sink.emit(io.helidon.http.sse.SseEvent.create(id + ":" + i)); if (i % 10 == 0) sleep(1); } } })
      .get("/big/{id}", (q, p) -> {
        String id = q.path().pathParameters().get("id");
        p.send((id + ";").repeat(200_000));
      })
    ).build().start();
  }
  int port() { return server.port(); }
  String base() { return "http://localhost:" + port(); }
  WebClient client() { return WebClient.builder().baseUri(base()).build(); }
  static void sleep(long ms) { if (ms>0) try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
  @Override public void close() { server.stop(); }
}
