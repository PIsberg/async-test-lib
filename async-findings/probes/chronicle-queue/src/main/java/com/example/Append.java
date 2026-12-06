package com.example;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import net.openhft.chronicle.queue.*;
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueueBuilder;

/** N appender threads (each its own appender) write M numbered messages; one tailer reads all; every (thread, seq) must appear once, in per-thread order. */
public final class Append {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 8), per = Integer.getInteger("per", 20000);
        var dir = Files.createTempDirectory("cq");
        try (ChronicleQueue q = SingleChronicleQueueBuilder.single(dir.toString()).build()) {
            var pool = Executors.newFixedThreadPool(threads); var done = new CountDownLatch(threads);
            var errors = new ConcurrentHashMap<String, LongAdder>();
            for (int t = 0; t < threads; t++) {
                final int id = t;
                pool.execute(() -> {
                    try {
                        var ap = q.createAppender();
                        for (int i = 0; i < per; i++) { try (var dc = ap.writingDocument()) { dc.wire().write("t").int32(id).write("s").int32(i); } }
                    } catch (Throwable e) { errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment(); }
                    finally { done.countDown(); }
                });
            }
            done.await(240, TimeUnit.SECONDS);
            var tailer = q.createTailer();
            var next = new int[threads]; long read = 0, outOfOrder = 0, dup = 0;
            var seen = new BitSet[threads]; for (int i = 0; i < threads; i++) seen[i] = new BitSet(per);
            while (true) {
                try (var dc = tailer.readingDocument()) {
                    if (!dc.isPresent()) break;
                    int t = dc.wire().read("t").int32(), s = dc.wire().read("s").int32();
                    read++;
                    if (seen[t].get(s)) dup++; seen[t].set(s);
                    if (s != next[t]) outOfOrder++; next[t] = s + 1;
                }
            }
            long missing = 0; for (int i = 0; i < threads; i++) missing += per - seen[i].cardinality();
            var err = new TreeMap<String, Long>(); errors.forEach((k, v) -> err.put(k, v.sum()));
            System.out.println("RESULT " + threads + " appenders x " + per + ": read " + read + " of " + ((long) threads * per) + ", missing " + missing + ", duplicate " + dup + ", out of per-thread order " + outOfOrder + ", appender errors " + err);
        }
        System.exit(0);
    }
}
