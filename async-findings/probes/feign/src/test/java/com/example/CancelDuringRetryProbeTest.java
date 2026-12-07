package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import feign.AsyncFeign;
import feign.Request;
import feign.Retryer;
import feign.http2client.Http2Client;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Eight callers share one AsyncFeign proxy. Each calls an endpoint that answers 503, which the ErrorDecoder makes
 * retryable, and cancels its future while the retryer sleeps (400 ms). After a cancel, no further request may reach the
 * server. Fails on 13.19.
 */
class CancelDuringRetryProbeTest {
    static Srv srv;
    static AsyncApi api;
    static final AtomicInteger seq = new AtomicInteger();
    static final LongAdder cancelled = new LongAdder(), sentAfterCancel = new LongAdder();

    @BeforeAll
    static void start() throws Exception {
        srv = new Srv();
        srv.failFirst = 1000;
        api = AsyncFeign.<Object>builder().client(new Http2Client())
                .options(new Request.Options(5, TimeUnit.SECONDS, 10, TimeUnit.SECONDS, true))
                .retryer(new Retryer.Default(400, 400, 5)).errorDecoder(Stress.RETRY_503)
                .target(AsyncApi.class, srv.url());
    }

    @AsyncTest(threads = 8, invocations = 10, timeoutMs = 120_000, useVirtualThreads = false)
    void cancelWhileTheRetryerSleeps() throws Exception {
        String id = "c" + seq.getAndIncrement();
        CompletableFuture<String> call = api.flaky(id);
        AtomicInteger hits;
        while ((hits = srv.perId.get("/flaky/" + id)) == null) Thread.sleep(5);
        Thread.sleep(100);                              // the first attempt got its 503, the retryer sleeps
        int atCancel = hits.get();
        if (call.cancel(true)) cancelled.increment();
        Thread.sleep(1000);                             // longer than the next retry would wait
        sentAfterCancel.add(hits.get() - atCancel);
    }

    @AfterAll
    static void verify() {
        srv.close();
        System.out.println("RESULT cancelled=" + cancelled + " requests sent after the cancel=" + sentAfterCancel);
        assertEquals(0, sentAfterCancel.sum(), "requests that reached the server after the caller cancelled");
    }
}
