package com.example;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import org.apache.tika.Tika;

/** One shared Tika facade; threads detect and extract text from distinct in-memory documents and compare with the single-thread answer. */
public final class Facade {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), per = Integer.getInteger("per", 300);
        var tika = new Tika();
        var docs = new ArrayList<byte[]>();
        var expectedType = new ArrayList<String>();
        var expectedText = new ArrayList<String>();
        for (int d = 0; d < 6; d++) {
            String s = switch (d % 3) {
                case 0 -> "<html><head><title>t" + d + "</title></head><body><p>hello doc " + d + "</p></body></html>";
                case 1 -> "<?xml version=\"1.0\"?><root><a>doc " + d + "</a></root>";
                default -> "plain text document number " + d + "\nsecond line";
            };
            docs.add(s.getBytes(StandardCharsets.UTF_8));
        }
        for (var b : docs) { expectedType.add(tika.detect(b)); expectedText.add(tika.parseToString(new ByteArrayInputStream(b))); }
        var badType = new LongAdder(); var badText = new LongAdder(); var ok = new LongAdder();
        var errors = new ConcurrentHashMap<String, LongAdder>();
        var pool = Executors.newFixedThreadPool(threads);
        var done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.execute(() -> {
                try {
                    for (int i = 0; i < per; i++) {
                        int d = (id + i) % docs.size();
                        var type = tika.detect(docs.get(d));
                        var text = tika.parseToString(new ByteArrayInputStream(docs.get(d)));
                        if (!type.equals(expectedType.get(d))) badType.increment();
                        if (!text.equals(expectedText.get(d))) badText.increment(); else ok.increment();
                    }
                } catch (Throwable e) {
                    errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment();
                } finally { done.countDown(); }
            });
        }
        done.await(280, TimeUnit.SECONDS);
        var err = new TreeMap<String, Long>(); errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT " + threads + " threads x " + per + ": text ok " + ok + ", wrong type " + badType + ", wrong text " + badText + ", exceptions " + err + " (types " + new TreeSet<>(expectedType) + ")");
        System.exit(0);
    }
}
