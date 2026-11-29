package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import mockwebserver3.Dispatcher;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.RecordedRequest;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants for OkHttp's async Dispatcher (maxRequestsPerHost 2) and ConnectionPool (2 idle) against an
 * in-process MockWebServer: every enqueued call completes with "ok"; the server never sees more than 2
 * requests at once; the dispatcher is empty at the end; at most 2 idle connections remain.
 */
class OkHttpDispatcherProbeTest {
    private MockWebServer server;
    private OkHttpClient client;
    private final AtomicInteger atServer = new AtomicInteger();
    private final AtomicInteger maxAtServer = new AtomicInteger();
    private final AtomicInteger enqueued = new AtomicInteger();
    private final AtomicInteger ok = new AtomicInteger();
    private final AtomicInteger failed = new AtomicInteger();

    @BeforeEach
    void setUp() throws IOException {
        server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override public MockResponse dispatch(RecordedRequest request) {
                maxAtServer.accumulateAndGet(atServer.incrementAndGet(), Math::max);
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                atServer.decrementAndGet();
                return new MockResponse.Builder().body("ok").build();
            }
        });
        server.start();
        client = new OkHttpClient.Builder().connectionPool(new ConnectionPool(2, 5, TimeUnit.MINUTES)).build();
        client.dispatcher().setMaxRequestsPerHost(2);
    }

    @AfterEach
    void tearDown() throws Exception {
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (ok.get() + failed.get() < enqueued.get() && System.nanoTime() < deadline) Thread.sleep(20);
        int running = client.dispatcher().runningCallsCount();
        int queued = client.dispatcher().queuedCallsCount();
        int idle = client.connectionPool().idleConnectionCount();
        client.dispatcher().executorService().shutdown();
        client.connectionPool().evictAll();
        server.close();
        assertEquals(0, failed.get(), "calls that failed");
        assertEquals(enqueued.get(), ok.get(), "calls completed ok");
        assertTrue(maxAtServer.get() <= 2, "requests at the server at once (maxRequestsPerHost 2): " + maxAtServer.get());
        assertEquals(0, running + queued, "calls still running or queued");
        assertTrue(idle <= 2, "idle connections (max 2): " + idle);
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void enqueue() {
        enqueued.incrementAndGet();
        client.newCall(new Request.Builder().url(server.url("/")).build()).enqueue(new Callback() {
            @Override public void onFailure(Call call, IOException e) { failed.incrementAndGet(); e.printStackTrace(); }
            @Override public void onResponse(Call call, Response response) throws IOException {
                try (response) {
                    if ("ok".equals(response.body().string())) ok.incrementAndGet(); else failed.incrementAndGet();
                }
            }
        });
    }
}
