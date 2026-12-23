package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.helidon.webclient.api.WebClient;
import io.helidon.webclient.spi.WebClientService;
import java.time.Duration;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * A WebClientService, written the way a tracing or metrics integration would, starts a span for each request and ends
 * it from request.whenComplete(). Eight threads share one client whose 60 ms read timeout is shorter than the 300 ms
 * route, so every request fails. Every span should still end.
 */
class FailedRequestCompletionProbeTest {
    static final LongAdder started = new LongAdder();
    static final LongAdder ended = new LongAdder();
    static final LongAdder failedCalls = new LongAdder();
    static Srv srv;
    static WebClient client;

    @BeforeAll
    static void start() {
        srv = new Srv();
        WebClientService spans = (chain, request) -> {
            started.increment();
            request.whenComplete().whenComplete((response, error) -> ended.increment());
            return chain.proceed(request);
        };
        client = WebClient.builder().baseUri(srv.base()).addService(spans).readTimeout(Duration.ofMillis(60)).build();
    }

    @AsyncTest(threads = 8, invocations = 5, timeoutMs = 300_000, useVirtualThreads = false)
    void requestThatTimesOut() {
        try {
            client.get("/slow/x").requestEntity(String.class);
        } catch (RuntimeException e) {
            failedCalls.increment();
        }
    }

    @AfterAll
    static void verify() throws Exception {
        Thread.sleep(1_000); // whenComplete callbacks may run on another thread
        System.out.println("RESULT requests=" + started.sum() + " failed=" + failedCalls.sum() + " whenComplete fired=" + ended.sum()
                + " never fired=" + (started.sum() - ended.sum()));
        srv.close();
        assertEquals(started.sum(), ended.sum(), "requests whose whenComplete() completed");
    }
}
