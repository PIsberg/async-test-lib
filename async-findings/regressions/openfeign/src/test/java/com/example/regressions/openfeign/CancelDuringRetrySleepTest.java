package com.example.regressions.openfeign;

// caught-by #2025: SPEC RunOutcomes.assertNotCalledBackAfterCancel

import com.example.regressions.usefulness.Usefulness;
import feign.AsyncFeign;
import feign.FeignException;
import feign.Param;
import feign.RequestLine;
import feign.RetryableException;
import feign.Retryer;
import feign.codec.ErrorDecoder;
import feign.http2client.Http2Client;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.RunOutcomes;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.openfeign.Runs.causeChain;
import static com.example.regressions.openfeign.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenFeign 13.19, {@code AsyncFeign} with the java11 {@code Http2Client}: {@code cancel(true)} on the
 * future of a call whose {@code Retryer} is sleeping before the next attempt does not stop that
 * attempt, so the server gets one more request after the caller cancelled (async-findings report 145,
 * defect 1, #2025). {@code AsynchronousMethodHandler.executeAndDecode} sleeps in
 * {@code shouldRetry}, then sends the next request without asking whether the result future is
 * done; {@code CancellableFuture.setInner} cancels it only once it is on the wire. The report saw the
 * hit count go from 1 at the cancel to 2 in 3 of 3 runs.
 *
 * <p>Four workers each call an endpoint that always answers 503, which the error decoder makes
 * retryable, with {@code Retryer.Default(400, 400, 5)} as in the report. A worker waits for the first
 * request to reach the server, waits 100 ms more, so the retryer is asleep, and cancels. The server
 * records each request as a callback of its call, and {@code assertNotCalledBackAfterCancel} fails a
 * call whose request came more than {@value #GRACE_MS} ms after the cancel returned (#1971); the
 * retry is due 300 ms after it. The twin is the same workload with a retryer
 * that, once the caller has cancelled, propagates instead of retrying; its calls must have reached
 * the server and been cancelled.
 */
class CancelDuringRetrySleepTest {

    private static final int THREADS = 4;
    /** How long a request already on the wire at the cancel may take to be recorded. */
    private static final long GRACE_MS = 100;
    /** How long a body waits after its cancel, for the retry that is due 300 ms after it. */
    private static final long WATCH_MS = 1_500;

    interface Unavailable {
        @RequestLine("GET /unavailable/{id}")
        CompletableFuture<String> call(@Param("id") String id);
    }

    private static final ErrorDecoder RETRY_503 = (key, response) -> response.status() == 503
            ? new RetryableException(503, "503", response.request().httpMethod(), (Long) null, response.request())
            : FeignException.errorStatus(key, response);

    /** Propagates instead of sleeping into another attempt once the caller has cancelled. */
    private static final class StopOnCancel implements Retryer {
        private final Retryer delegate;
        private final AtomicBoolean cancelled;

        StopOnCancel(Retryer delegate, AtomicBoolean cancelled) {
            this.delegate = delegate;
            this.cancelled = cancelled;
        }

        @Override
        public void continueOrPropagate(RetryableException e) {
            delegate.continueOrPropagate(e);
            if (cancelled.get()) {
                throw e;
            }
        }

        @Override
        public Retryer clone() {
            return new StopOnCancel(delegate.clone(), cancelled);
        }
    }

    private static void run(boolean stopOnCancel) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        RunOutcomes outcomes = new RunOutcomes();
        try (EchoServer server = new EchoServer(path -> outcomes.recordCallback(path, "request"))) {
            Http2Client client = new Http2Client();
            Usefulness.run(config(THREADS, 3).build(), () -> {
                int body = bodies.getAndIncrement();
                String id = "call-" + body;
                String path = "/unavailable/" + id;
                AtomicBoolean cancelled = new AtomicBoolean();
                Retryer retryer = new Retryer.Default(400, 400, 5);
                Unavailable api = AsyncFeign.<Object>builder().client(client).errorDecoder(RETRY_503)
                        .retryer(stopOnCancel ? new StopOnCancel(retryer, cancelled) : retryer)
                        .target(Unavailable.class, server.url());
                CompletableFuture<String> call = api.call(id);
                long deadline = System.nanoTime() + 10_000_000_000L;
                while (server.hits(path) < 1) {
                    if (System.nanoTime() > deadline) {
                        throw new AssertionError("the first request of " + id + " never reached the server");
                    }
                    Thread.sleep(5);
                }
                Thread.sleep(100); // the 503 is back and the retryer sleeps 400 ms
                cancelled.set(true);
                boolean wasCancelled = call.cancel(true);
                outcomes.recordCancelled(path);
                Thread.sleep(WATCH_MS);
                if (!wasCancelled || !call.isCancelled()) {
                    throw new AssertionError(id + " was not cancelled: cancel returned " + wasCancelled);
                }
            });
        }
        outcomes.assertNotCalledBackAfterCancel(Duration.ofMillis(GRACE_MS));
    }

    @Test
    @Tag("async-finding-2025")
    void aCancelDuringTheRetrySleepStillSendsAnotherRequest() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        assertTrue(causeChain(thrown).contains("were called back after the cancel had returned"), causeChain(thrown));
    }

    @Test
    void aRetryerThatStopsOnCancelSendsNothingMore() throws Throwable {
        run(true);
    }
}
