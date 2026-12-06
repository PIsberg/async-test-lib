package com.example;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/** An HTTP/1.1 keep-alive server that answers every GET with its own path, after a random delay in [from, to] ms. */
public final class Echo implements AutoCloseable {
    public final HttpServer server;
    public final LongAdder seen = new LongAdder();
    private final ScheduledExecutorService delays = Executors.newScheduledThreadPool(4, r -> {
        var t = new Thread(r, "echo-delay");
        t.setDaemon(true);
        return t;
    });

    public Echo(int from, int to) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 1024);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            var t = new Thread(r, "echo-http");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/", exchange -> {
            seen.increment();
            String path = exchange.getRequestURI().getPath();
            long delay = from + ThreadLocalRandom.current().nextLong(to - from + 1);
            delays.schedule(() -> {
                try (exchange) {
                    byte[] body = path.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                } catch (IOException e) {
                    // the client gave up
                }
            }, delay, TimeUnit.MILLISECONDS);
        });
        server.start();
    }

    public String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
