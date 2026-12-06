package com.example;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;
import org.tinylog.Logger;

/**
 * Configure with -Dtinylog.writer=file -Dtinylog.writer.file=DIR/log.txt (+ policies, backups, writingthread).
 * N threads log M messages "id|i|PAYLOAD"; afterwards every file under DIR is read and each message must appear once, intact.
 * {@code -Dthreads=16 -Dper=2000 -Ddir=...}
 */
public final class Log {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), per = Integer.getInteger("per", 2000);
        var dir = Paths.get(System.getProperty("dir"));
        var payload = "x".repeat(60);
        var pool = Executors.newFixedThreadPool(threads);
        var done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.execute(() -> { try { for (int i = 0; i < per; i++) Logger.info("M|" + id + "|" + i + "|" + payload + "|E"); } finally { done.countDown(); } });
        }
        done.await(120, TimeUnit.SECONDS);
        org.tinylog.provider.ProviderRegistry.getLoggingProvider().shutdown();
        var seen = new HashMap<String, Integer>();
        int torn = 0, files = 0;
        try (var s = Files.list(dir)) {
            for (var f : s.collect(Collectors.toList())) {
                files++;
                for (var line : Files.readAllLines(f)) {
                    int at = line.indexOf("M|");
                    if (at < 0) continue;
                    var body = line.substring(at);
                    var parts = body.split("\\|");
                    if (parts.length != 5 || !parts[3].equals(payload) || !parts[4].equals("E")) { torn++; continue; }
                    seen.merge(parts[1] + "|" + parts[2], 1, Integer::sum);
                }
            }
        }
        int missing = 0, dup = 0;
        for (int t = 0; t < threads; t++) for (int i = 0; i < per; i++) { int c = seen.getOrDefault(t + "|" + i, 0); if (c == 0) missing++; else if (c > 1) dup++; }
        System.out.println("RESULT " + threads + " threads x " + per + " messages, " + files + " files: missing " + missing + ", duplicated " + dup + ", torn lines " + torn);
        System.exit(0);
    }
}
