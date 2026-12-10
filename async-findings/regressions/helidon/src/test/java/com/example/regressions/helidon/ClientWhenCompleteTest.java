package com.example.regressions.helidon;

// caught-by #2004: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import io.helidon.webclient.api.WebClient;
import io.helidon.webclient.spi.WebClientService;
import io.helidon.webserver.WebServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.helidon.Runs.causeChain;
import static com.example.regressions.helidon.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Helidon 27.0.2 {@code helidon-webclient}: when a request fails before a response exists, a read
 * timeout here, {@code ClientRequestBase.invokeServices} lets the exception out of the service chain
 * without completing the request's {@code whenSent()} and {@code whenComplete()} stages, so a client
 * service that ends a span or a timer from {@code whenComplete()} never does (async-findings report
 * 138, defect 3, #2004). The report's span service ended 0 of 20 spans on a read timeout, 0 of 10 on
 * connection refused and 10 of 20 on an interrupt, and 20 of 20 for normal, 404 and POST requests.
 *
 * <p>4 workers x 5 rounds share one client with a 60 ms read timeout against a loopback Helidon
 * server whose route answers after 300 ms; no other host is contacted. Every request must time out,
 * and its {@code whenComplete()} stage must then complete within 2 s. The twin keeps the same timed
 * out requests and ends the span around {@code chain.proceed} instead, the way Helidon's own
 * {@code WebClientTracing} does, and asserts that all 20 spans ended with the request's exception.
 */
class ClientWhenCompleteTest {

    private static final int THREADS = 4;
    private static final int ROUNDS = 5;
    private static final long BOUND_MS = 2_000;

    /** The span the client service opened for the request this thread is making. */
    private static final ThreadLocal<CompletableFuture<Throwable>> SPAN = new ThreadLocal<>();

    private static WebServer server;

    @BeforeAll
    static void start() {
        server = WebServer.builder().host("localhost").port(0).routing(r -> r
                .get("/slow/{id}", (req, res) -> {
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    res.send("slow:" + req.path().pathParameters().get("id"));
                })).build().start();
    }

    @AfterAll
    static void stop() {
        server.stop();
    }

    /** Opens a span per request and ends it from whenComplete(), as a third-party tracing service would. */
    private static WebClientService endsFromWhenComplete() {
        return (chain, req) -> {
            CompletableFuture<Throwable> span = new CompletableFuture<>();
            SPAN.set(span);
            req.whenComplete().whenComplete((res, failure) -> span.complete(failure));
            return chain.proceed(req);
        };
    }

    /** Ends the span when proceed returns or throws. */
    private static WebClientService endsAroundProceed() {
        return (chain, req) -> {
            CompletableFuture<Throwable> span = new CompletableFuture<>();
            SPAN.set(span);
            try {
                var res = chain.proceed(req);
                span.complete(null);
                return res;
            } catch (RuntimeException failure) {
                span.complete(failure);
                throw failure;
            }
        };
    }

    private static void run(WebClientService service) throws Throwable {
        WebClient client = WebClient.builder().baseUri("http://localhost:" + server.port())
                .readTimeout(Duration.ofMillis(60)).addService(service).build();
        AtomicInteger next = new AtomicInteger();
        AtomicInteger endedWithFailure = new AtomicInteger();
        Usefulness.run(config(THREADS, ROUNDS).build(), () -> {
            String id = "r" + next.getAndIncrement();
            SPAN.remove();
            RuntimeException timedOut = null;
            try {
                String body = client.get("/slow/" + id).requestEntity(String.class);
                throw new AssertionError("the 60 ms read timeout did not fire on a 300 ms route: " + body);
            } catch (RuntimeException expected) {
                timedOut = expected;
            }
            CompletableFuture<Throwable> span = SPAN.get();
            if (span == null) {
                throw new AssertionError("the client service did not run for " + id, timedOut);
            }
            Throwable ended;
            try {
                ended = span.get(BOUND_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException pending) {
                throw new AssertionError("whenComplete() still pending " + BOUND_MS + " ms after the request failed with "
                        + timedOut, timedOut);
            }
            if (ended == null) {
                throw new AssertionError("the span of a failed request ended as a success", timedOut);
            }
            endedWithFailure.incrementAndGet();
        });
        assertEquals(THREADS * ROUNDS, endedWithFailure.get(), "spans ended with the request's failure");
    }

    @Test
    @Tag("async-finding-2004")
    void whenCompleteIsNeverCompletedAfterAReadTimeout() {
        Throwable thrown = assertThrows(AssertionError.class, () -> run(endsFromWhenComplete()));
        assertTrue(causeChain(thrown).contains("whenComplete() still pending"), causeChain(thrown));
    }

    @Test
    void aSpanEndedAroundProceedEndsOnEveryReadTimeout() throws Throwable {
        run(endsAroundProceed());
    }
}
