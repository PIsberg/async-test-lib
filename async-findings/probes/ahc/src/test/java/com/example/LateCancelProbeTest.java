package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import org.asynchttpclient.AsyncCompletionHandler;
import org.asynchttpclient.AsyncHttpClient;
import org.asynchttpclient.Dsl;
import org.asynchttpclient.Response;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/**
 * 8 threads share one client. Each waits for its response, then cancels the future in a finally block, the usual cleanup
 * idiom. A handler told onCompleted must not then be told onThrowable. Fails on 3.0.15.
 */
class LateCancelProbeTest {
    static final LongAdder completedThenThrowable = new LongAdder(), total = new LongAdder();
    static final Echo echo;
    static final AsyncHttpClient client = Dsl.asyncHttpClient();

    static {
        try {
            echo = new Echo(1, 3);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @AsyncTest(threads = 8, invocations = 250, timeoutMs = 250_000, useVirtualThreads = false)
    void cancelAfterCompletion() throws Exception {
        AtomicBoolean completed = new AtomicBoolean(), both = new AtomicBoolean();
        var future = client.prepareGet(echo.url("/x")).execute(new AsyncCompletionHandler<Response>() {
            @Override
            public Response onCompleted(Response response) {
                completed.set(true);
                return response;
            }

            @Override
            public void onThrowable(Throwable t) {
                if (completed.get()) both.set(true);
            }
        });
        try {
            future.get();
        } finally {
            future.cancel(true);
        }
        Thread.sleep(5);
        total.increment();
        if (both.get()) completedThenThrowable.increment();
    }

    @AfterAll
    static void verify() throws Exception {
        System.out.println("RESULT requests=" + total + " told onCompleted then onThrowable=" + completedThenThrowable);
        client.close();
        echo.close();
        assertEquals(0, completedThenThrowable.sum(), "handlers told onThrowable after onCompleted");
    }
}
