package com.example;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import org.asynchttpclient.Dsl;

/**
 * The usual cleanup: wait for the response, then cancel the future in a finally block ({@code -Dcancel=true}).
 * Other threads share the client and its pooled connection. Counts requests that failed, which the server answers.
 * {@code -Dcancel=false} is the control.
 */
public final class LateCancel {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Boolean.parseBoolean(System.getProperty("cancel", "true")), Integer.getInteger("requests", 20000), Integer.getInteger("threads", 16), Integer.getInteger("connections", 0)));
        System.exit(0);
    }

    public static String run(boolean cancel, int requests, int threads, int connections) throws Exception {
        var outcomes = new ConcurrentHashMap<String, LongAdder>();
        var wrong = new LongAdder();
        try (var echo = new Echo(1, 3); var client = Dsl.asyncHttpClient(Dsl.config())) {
            var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
            var latch = new CountDownLatch(requests);
            for (int i = 0; i < requests; i++) {
                final int n = i;
                pool.execute(() -> {
                    String path = "/r" + n;
                    var f = client.prepareGet(echo.url(path)).execute();
                    try {
                        var r = f.get(30, TimeUnit.SECONDS);
                        if (!r.getResponseBody().equals(path)) wrong.increment();
                        outcomes.computeIfAbsent("completed", k -> new LongAdder()).increment();
                    } catch (Exception e) {
                        Throwable c = e.getCause() != null ? e.getCause() : e;
                        outcomes.computeIfAbsent("failed " + c.getClass().getSimpleName(), k -> new LongAdder()).increment();
                    } finally {
                        if (cancel) f.cancel(true);
                        latch.countDown();
                    }
                });
            }
            latch.await(250, TimeUnit.SECONDS);
            pool.shutdownNow();
            var shown = new TreeMap<String, Long>();
            for (Map.Entry<String, LongAdder> e : outcomes.entrySet()) shown.put(e.getKey(), e.getValue().sum());
            return requests + " requests, " + threads + " threads, " + connections + " connections, cancel after completion " + cancel + ": " + shown + ", wrong body " + wrong + ", requests at server " + echo.seen;
        }
    }
}
