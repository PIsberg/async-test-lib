package com.example;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import org.asynchttpclient.AsyncCompletionHandler;
import org.asynchttpclient.Dsl;
import org.asynchttpclient.Response;

/**
 * The AsyncHandler contract: exactly one of onCompleted or onThrowable. Requests are cancelled while the response is
 * arriving ({@code -Dfrom=5 -Dto=10}, cancelled after {@code -Dcancelafter=2} ms). Counts the callback sequences seen.
 */
public final class Twice {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Integer.getInteger("from", 5), Integer.getInteger("to", 10), Integer.getInteger("cancelafter", 2), Integer.getInteger("requests", 20000)));
        System.exit(0);
    }

    public static String run(int from, int to, int cancelAfter, int requests) throws Exception {
        var sequences = new ConcurrentHashMap<String, LongAdder>();
        try (var echo = new Echo(from, to); var client = Dsl.asyncHttpClient(Dsl.config().setMaxConnectionsPerHost(32))) {
            var pool = java.util.concurrent.Executors.newFixedThreadPool(16);
            var latch = new CountDownLatch(requests);
            for (int i = 0; i < requests; i++) {
                pool.execute(() -> {
                    var seq = new StringBuffer();
                    var f = client.prepareGet(echo.url("/x")).execute(new AsyncCompletionHandler<Response>() {
                        @Override
                        public Response onCompleted(Response r) {
                            seq.append("completed ");
                            return r;
                        }

                        @Override
                        public void onThrowable(Throwable t) {
                            seq.append("throwable(" + t.getClass().getSimpleName() + ") ");
                        }
                    });
                    try {
                        Thread.sleep(cancelAfter);
                        f.cancel(true);
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        return;
                    }
                    sequences.computeIfAbsent(seq.toString().trim(), k -> new LongAdder()).increment();
                    latch.countDown();
                });
            }
            latch.await(200, TimeUnit.SECONDS);
            pool.shutdownNow();
        }
        var shown = new TreeMap<String, Long>();
        for (Map.Entry<String, LongAdder> e : sequences.entrySet()) shown.put(e.getKey().isEmpty() ? "(no callback)" : e.getKey(), e.getValue().sum());
        return "cancel after " + cancelAfter + " ms, response after " + from + " to " + to + " ms, " + requests + " requests: " + shown;
    }
}
