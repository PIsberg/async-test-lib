package com.example;

import java.util.concurrent.atomic.LongAdder;
import org.asynchttpclient.AsyncCompletionHandler;
import org.asynchttpclient.AsyncHttpClient;
import org.asynchttpclient.Dsl;
import org.asynchttpclient.Response;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/** Each worker waits for its response, then cancels the future in a finally block. No assertion; handler callbacks counted. */
class LateCancelTest {
    static final LongAdder completedThenThrowable = new LongAdder();
    static final LongAdder total = new LongAdder();
    static final Echo echo;
    static final AsyncHttpClient client = Dsl.asyncHttpClient();

    static {
        try {
            echo = new Echo(1, 3);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @AsyncTest(threads = 8, invocations = 250, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void cancelAfterCompletion() throws Exception {
        var completed = new java.util.concurrent.atomic.AtomicBoolean();
        var both = new java.util.concurrent.atomic.AtomicBoolean();
        var f = client.prepareGet(echo.url("/x")).execute(new AsyncCompletionHandler<Response>() {
            @Override
            public Response onCompleted(Response r) {
                completed.set(true);
                return r;
            }

            @Override
            public void onThrowable(Throwable t) {
                if (completed.get()) both.set(true);
            }
        });
        try {
            f.get();
        } finally {
            f.cancel(true);
        }
        Thread.sleep(5);
        total.increment();
        if (both.get()) completedThenThrowable.increment();
    }

    @AfterAll
    static void report() throws Exception {
        System.out.println("RESULT requests=" + total + " told onCompleted then onThrowable=" + completedThenThrowable);
        client.close();
        echo.close();
    }
}
