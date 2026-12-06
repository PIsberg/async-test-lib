package com.example;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.core.FileAppender;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import net.logstash.logback.appender.LoggingEventAsyncDisruptorAppender;
import net.logstash.logback.encoder.LogstashEncoder;
import org.slf4j.LoggerFactory;

/** -Dmode=async|direct. N threads log M events; the context is stopped; every event must appear once in the file. */
public final class Drain {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), per = Integer.getInteger("per", 5000);
        var mode = System.getProperty("mode", "async");
        var dir = Files.createTempDirectory("ls");
        var ctx = (LoggerContext) LoggerFactory.getILoggerFactory();
        ctx.reset();
        var enc = new LogstashEncoder(); enc.setContext(ctx); enc.start();
        var file = new FileAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        file.setContext(ctx); file.setFile(dir.resolve("log.json").toString()); file.setEncoder(enc); file.setName("file");
        Logger root = ctx.getLogger("ROOT");
        if (mode.equals("async")) {
            var async = new LoggingEventAsyncDisruptorAppender();
            async.setContext(ctx); async.setName("async"); async.setRingBufferSize(Integer.getInteger("ring", 1 << 16));
            async.addAppender(file); async.start(); root.addAppender(async);
        } else { file.start(); root.addAppender(file); }
        var log = LoggerFactory.getLogger("probe");
        var pool = Executors.newFixedThreadPool(threads);
        var done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.execute(() -> { try { for (int i = 0; i < per; i++) log.info("M|{}|{}|E", id, i); } finally { done.countDown(); } });
        }
        done.await(120, TimeUnit.SECONDS);
        long t0 = System.nanoTime();
        ctx.stop();
        long stopMs = (System.nanoTime() - t0) / 1_000_000;
        var seen = new HashMap<String, Integer>();
        for (var line : Files.readAllLines(dir.resolve("log.json"))) {
            int a = line.indexOf("M|"); if (a < 0) continue;
            int b = line.indexOf("|E", a); if (b < 0) continue;
            seen.merge(line.substring(a, b), 1, Integer::sum);
        }
        int missing = 0, dup = 0;
        for (int t = 0; t < threads; t++) for (int i = 0; i < per; i++) { int c = seen.getOrDefault("M|" + t + "|" + i, 0); if (c == 0) missing++; else if (c > 1) dup++; }
        System.out.println("RESULT mode=" + mode + " " + threads + " threads x " + per + ": missing " + missing + ", duplicated " + dup + ", ctx.stop " + stopMs + " ms");
        System.exit(0);
    }
}
