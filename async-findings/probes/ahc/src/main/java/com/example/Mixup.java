package com.example;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.LongAdder;
import org.asynchttpclient.AsyncCompletionHandler;
import org.asynchttpclient.Dsl;
import org.asynchttpclient.ListenableFuture;
import org.asynchttpclient.Response;

/**
 * Many requests with a request timeout near the server delay, some cancelled. Each response must carry its own path.
 * {@code -Dfrom=40 -Dto=60 -Dtimeout=50 -Drequests=20000 -Dcancel=10 -Dthreads=16}
 */
public final class Mixup {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Integer.getInteger("from", 40), Integer.getInteger("to", 60), Integer.getInteger("timeout", 50),
                Integer.getInteger("requests", 20000), Integer.getInteger("cancel", 10), Integer.getInteger("threads", 16)));
        System.exit(0);
    }

    public static String run(int from, int to, int timeoutMs, int requests, int cancelPercent, int threads) throws Exception {
        var outcomes = new ConcurrentHashMap<String, LongAdder>();
        var wrong = new LongAdder();
        var both = new LongAdder();
        var hung = new LongAdder();
        var lateAfterCancel = new LongAdder();
        try (var echo = new Echo(from, to);
                var client = Dsl.asyncHttpClient(Dsl.config().setRequestTimeout(java.time.Duration.ofMillis(timeoutMs)).setReadTimeout(java.time.Duration.ofMillis(timeoutMs * 4L))
                        .setMaxConnectionsPerHost(32).setKeepAlive(true))) {
            var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
            var latch = new CountDownLatch(requests);
            for (int i = 0; i < requests; i++) {
                final int n = i;
                pool.execute(() -> {
                    String path = "/r" + n;
                    var completed = new LongAdder();
                    var failed = new LongAdder();
                    var cancelledAt = new java.util.concurrent.atomic.AtomicBoolean();
                    ListenableFuture<Response> f = client.prepareGet(echo.url(path)).execute(new AsyncCompletionHandler<Response>() {
                        @Override
                        public Response onCompleted(Response r) {
                            completed.increment();
                            if (!r.getResponseBody().equals(path)) wrong.increment();
                            if (cancelledAt.get()) lateAfterCancel.increment();
                            return r;
                        }

                        @Override
                        public void onThrowable(Throwable t) {
                            failed.increment();
                        }
                    });
                    try {
                        if (n % 100 < cancelPercent) {
                            Thread.sleep(from / 2);
                            cancelledAt.set(true);
                            f.cancel(true);
                            outcomes.computeIfAbsent("cancelled", k -> new LongAdder()).increment();
                        } else {
                            f.get(10, TimeUnit.SECONDS);
                            outcomes.computeIfAbsent("completed", k -> new LongAdder()).increment();
                        }
                    } catch (ExecutionException e) {
                        outcomes.computeIfAbsent(e.getCause().getClass().getSimpleName(), k -> new LongAdder()).increment();
                    } catch (TimeoutException e) {
                        hung.increment();
                    } catch (Exception e) {
                        outcomes.computeIfAbsent("other " + e.getClass().getSimpleName(), k -> new LongAdder()).increment();
                    }
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException ignored) {
                        // done
                    }
                    if (completed.sum() + failed.sum() > 1) both.increment();
                    latch.countDown();
                });
            }
            latch.await(300, TimeUnit.SECONDS);
            pool.shutdownNow();
            var shown = new TreeMap<String, Long>();
            for (Map.Entry<String, LongAdder> e : outcomes.entrySet()) shown.put(e.getKey(), e.getValue().sum());
            return "delay " + from + " to " + to + " ms, request timeout " + timeoutMs + " ms, " + requests + " requests, " + cancelPercent + "% cancelled: " + shown
                    + ", wrong body " + wrong + ", handler told twice " + both + ", future never done within 10 s " + hung + ", onCompleted after cancel() " + lateAfterCancel + ", requests at server " + echo.seen;
        }
    }
}
