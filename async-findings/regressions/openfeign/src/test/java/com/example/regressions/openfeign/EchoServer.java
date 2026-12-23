package com.example.regressions.openfeign;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * A loopback JDK {@code HttpServer}: {@code /echo/<id>} answers 200 with its path, {@code /unavailable/<id>}
 * always answers 503. It counts the requests per path.
 */
final class EchoServer implements AutoCloseable {

    private final HttpServer http;
    private final ExecutorService pool = Executors.newFixedThreadPool(16);
    private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();

    EchoServer() throws IOException {
        this(path -> { });
    }

    /** @param onRequest told the path of every request as it arrives */
    EchoServer(Consumer<String> onRequest) throws IOException {
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 512);
        http.setExecutor(pool);
        http.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            onRequest.accept(path);
            exchange.getRequestBody().readAllBytes();
            hits.computeIfAbsent(path, p -> new AtomicInteger()).incrementAndGet();
            if (path.startsWith("/unavailable/")) {
                exchange.sendResponseHeaders(503, -1);
            } else {
                byte[] body = path.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        http.start();
    }

    String url() {
        return "http://127.0.0.1:" + http.getAddress().getPort();
    }

    int hits(String path) {
        AtomicInteger count = hits.get(path);
        return count == null ? 0 : count.get();
    }

    @Override
    public void close() {
        http.stop(0);
        pool.shutdownNow();
    }
}
