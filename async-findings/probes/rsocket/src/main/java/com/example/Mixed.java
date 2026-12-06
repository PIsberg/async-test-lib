package com.example;

import io.rsocket.util.DefaultPayload;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * {@code -Dthreads} threads share the client; each does {@code -Dops} request-responses and as many fire-and-forgets,
 * while the connection is cut {@code -Dcuts} times, at random intervals up to {@code -Devery} ms.
 */
public final class Mixed {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), ops = Integer.getInteger("ops", 500);
        int cuts = Integer.getInteger("cuts", 30), every = Integer.getInteger("every", 150);
        String padding = " ".repeat(Integer.getInteger("size", 0));
        try (var echo = new Echo()) {
            var ok = new AtomicInteger();
            var wrong = new AtomicInteger();
            var failed = new ConcurrentLinkedQueue<String>();
            var finished = new CountDownLatch(threads);
            for (int t = 0; t < threads; t++) {
                int id = t;
                var worker = new Thread(() -> {
                    for (int i = 0; i < ops; i++) {
                        String key = id + "-" + i;
                        try {
                            echo.client.fireAndForget(DefaultPayload.create(key + padding)).block(Duration.ofSeconds(20));
                            String reply = echo.client.requestResponse(DefaultPayload.create(key + padding)).map(Echo::text).block(Duration.ofSeconds(20));
                            if (("re:" + key).equals(reply)) ok.incrementAndGet();
                            else wrong.incrementAndGet();
                            Thread.sleep(Integer.getInteger("pause", 5));
                        } catch (Exception e) {
                            failed.add(key + " " + e);
                            break;
                        }
                    }
                    finished.countDown();
                });
                worker.setDaemon(true);
                worker.start();
            }
            int made = 0;
            while (made < cuts && finished.getCount() > 0) {
                Thread.sleep(ThreadLocalRandom.current().nextInt(1, every + 1));
                echo.proxy.cut();
                made++;
            }
            finished.await(120, TimeUnit.SECONDS);
            Thread.sleep(2000);
            long missing = 0, repeated = 0;
            for (int t = 0; t < threads; t++) {
                for (int i = 0; i < ops; i++) {
                    Integer n = echo.fired.get(t + "-" + i);
                    if (n == null) missing++;
                    else if (n > 1) repeated += n - 1;
                }
            }
            System.out.println("RESULT cuts=" + made + ": responses ok=" + ok + "/" + threads * ops + " wrong=" + wrong + " threads that failed=" + failed.size()
                    + " fire-and-forget never received=" + missing + " repeated=" + repeated + " client disposed=" + echo.client.isDisposed());
            failed.stream().limit(4).forEach(f -> System.out.println("RESULT   " + f));
        }
        System.exit(0);
    }
}
