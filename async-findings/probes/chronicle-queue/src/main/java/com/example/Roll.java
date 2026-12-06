package com.example;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import net.openhft.chronicle.core.time.SetTimeProvider;
import net.openhft.chronicle.queue.*;
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueueBuilder;

/** Appenders and a live tailer while a test clock moves a MINUTELY queue across many cycles. */
public final class Roll {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 8), per = Integer.getInteger("per", 20000);
        var tp = new SetTimeProvider(1_700_000_000_000L);
        var dir = Files.createTempDirectory("cqr");
        try (ChronicleQueue q = SingleChronicleQueueBuilder.single(dir.toString()).rollCycle(net.openhft.chronicle.queue.rollcycles.LegacyRollCycles.MINUTELY).timeProvider(tp).build()) {
            var pool = Executors.newFixedThreadPool(threads + 1); var done = new CountDownLatch(threads);
            var stop = new AtomicBoolean(); var errors = new ConcurrentHashMap<String, LongAdder>();
            pool.execute(() -> { while (!stop.get()) { tp.advanceMillis(Long.getLong("adv", 20_000)); try { Thread.sleep(Long.getLong("sl", 1)); } catch (InterruptedException e) { return; } } });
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
            done.await(240, TimeUnit.SECONDS); stop.set(true);
            var tailer = q.createTailer();
            var seen = new BitSet[threads]; for (int i = 0; i < threads; i++) seen[i] = new BitSet(per);
            long read = 0, dup = 0;
            while (true) {
                try (var dc = tailer.readingDocument()) {
                    if (!dc.isPresent()) break;
                    int t = dc.wire().read("t").int32(), s = dc.wire().read("s").int32();
                    read++; if (seen[t].get(s)) dup++; seen[t].set(s);
                }
            }
            long missing = 0; for (int i = 0; i < threads; i++) missing += per - seen[i].cardinality();
            var err = new TreeMap<String, Long>(); errors.forEach((k, v) -> err.put(k, v.sum()));
            System.out.println("RESULT rolling " + threads + " appenders x " + per + ": read " + read + " of " + ((long) threads * per) + ", missing " + missing + ", duplicate " + dup + ", cycles " + "n/a" + ", errors " + err);
        }
        System.exit(0);
    }
}
