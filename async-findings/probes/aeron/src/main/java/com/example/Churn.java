package com.example;

import io.aeron.Aeron;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import java.nio.file.Files;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * Threads open and close publications and subscriptions on one UDP channel while offering and polling. A message
 * offered with a positive position to a connected publication must reach a subscription that was open for the whole
 * time. Counts exceptions and messages that did not arrive. {@code -Dthreads=6 -Dseconds=20}
 */
public final class Churn {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Integer.getInteger("threads", 6), Integer.getInteger("seconds", 20), System.getProperty("mode", "SHARED")));
        System.exit(0);
    }

    public static String run(int threads, int seconds, String mode) throws Exception {
        var dir = Files.createTempDirectory("aeron-churn").toString();
        var ctx = new MediaDriver.Context().aeronDirectoryName(dir).threadingMode(ThreadingMode.valueOf(mode)).dirDeleteOnStart(true).dirDeleteOnShutdown(true);
        Map<String, LongAdder> problems = new ConcurrentHashMap<>();
        var offered = new LongAdder();
        var received = new LongAdder();
        var cycles = new LongAdder();
        String channel = "aeron:udp?endpoint=localhost:24325";
        try (var driver = MediaDriver.launch(ctx); var aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(dir))) {
            Subscription steady = aeron.addSubscription(channel, 7);
            Publication steadyPub = aeron.addPublication(channel, 7);
            long end = System.nanoTime() + seconds * 1_000_000_000L;
            var workers = new Thread[threads];
            for (int t = 0; t < threads; t++) {
                final int id = t;
                workers[t] = new Thread(() -> {
                    var buf = new UnsafeBuffer(new byte[64]);
                    try {
                        while (System.nanoTime() < end) {
                            int stream = 8 + id % 2;
                            try (var pub = aeron.addPublication(channel, stream); var sub = aeron.addSubscription(channel, stream)) {
                                for (int i = 0; i < 50; i++) {
                                    pub.offer(buf, 0, 64);
                                    sub.poll((b, o, l, h) -> { }, 10);
                                }
                            }
                            cycles.increment();
                            if (id == 0) {
                                long r = steadyPub.offer(buf, 0, 64);
                                if (r > 0) offered.increment();
                            }
                        }
                    } catch (Throwable e) {
                        problems.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment();
                    }
                });
                workers[t].start();
            }
            var reader = new Thread(() -> {
                while (System.nanoTime() < end + 3_000_000_000L) received.add(steady.poll((b, o, l, h) -> { }, 64));
            });
            reader.start();
            for (var w : workers) w.join();
            reader.join();
            var shown = new TreeMap<String, Long>();
            problems.forEach((k, v) -> shown.put(k, v.sum()));
            return mode + " threading, " + threads + " threads, " + seconds + " s: open/close cycles " + cycles + ", steady messages offered " + offered + " received " + received + ", problems " + shown;
        }
    }
}
