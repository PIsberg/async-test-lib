package com.example;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.Level;
import java.util.logging.Handler;
import java.util.stream.*;
import org.jboss.logmanager.ExtLogRecord;
import org.jboss.logmanager.formatters.PatternFormatter;
import org.jboss.logmanager.handlers.*;

/** -Dmode=size|periodic|async  Threads publish M records each; every file under DIR is read; each message must appear once, intact. */
public final class Rotate {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), per = Integer.getInteger("per", 3000);
        var dir = Files.createTempDirectory("jl");
        var file = dir.resolve("log.txt").toFile();
        var payload = "x".repeat(60);
        var mode = System.getProperty("mode", "size");
        Handler h;
        var size = new SizeRotatingFileHandler(file, false, 64 * 1024, 100000);
        size.setMaxBackupIndex(1000); size.setRotateSize(64 * 1024);
        size.setFormatter(new PatternFormatter("%s%n"));
        size.setAutoFlush(!Boolean.getBoolean("noflush"));
        if (mode.equals("async")) { var a = new AsyncHandler(1_000_000); a.addHandler(size); h = a; } else h = size;
        var pool = Executors.newFixedThreadPool(threads);
        var done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.execute(() -> { try { for (int i = 0; i < per; i++) h.publish(new ExtLogRecord(Level.INFO, "M|" + id + "|" + i + "|" + payload + "|E", "x")); } finally { done.countDown(); } });
        }
        done.await(120, TimeUnit.SECONDS);
        if (Long.getLong("wait", 0L) > 0) Thread.sleep(Long.getLong("wait", 0L)); h.flush(); h.close();
        var seen = new HashMap<String, Integer>();
        int torn = 0, files = 0;
        try (var s = Files.list(dir)) {
            for (var f : s.collect(Collectors.toList())) {
                files++;
                for (var line : Files.readAllLines(f)) {
                    int at = line.indexOf("M|");
                    if (at < 0) { if (!line.isBlank()) torn++; continue; }
                    var parts = line.substring(at).split("\\|");
                    if (parts.length != 5 || !parts[3].equals(payload) || !parts[4].equals("E")) { torn++; continue; }
                    seen.merge(parts[1] + "|" + parts[2], 1, Integer::sum);
                }
            }
        }
        int missing = 0, dup = 0;
        for (int t = 0; t < threads; t++) for (int i = 0; i < per; i++) { int c = seen.getOrDefault(t + "|" + i, 0); if (c == 0) missing++; else if (c > 1) dup++; }
        System.out.println("RESULT mode=" + mode + " " + threads + " threads x " + per + ", " + files + " files: missing " + missing + ", duplicated " + dup + ", torn lines " + torn);
        System.exit(0);
    }
}
