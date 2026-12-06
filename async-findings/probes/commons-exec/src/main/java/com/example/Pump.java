package com.example;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import org.apache.commons.exec.CommandLine;
import org.apache.commons.exec.DefaultExecutor;
import org.apache.commons.exec.PumpStreamHandler;

/**
 * Runs {@code cmd /c type file} for a file of known size from many threads, capturing stdout. The captured size must
 * equal the file size. {@code -Dprocs=100 -Dthreads=16 -DfileKb=4096}
 */
public final class Pump {
    public static void main(String[] args) throws Exception {
        int procs = Integer.getInteger("procs", 100), threads = Integer.getInteger("threads", 16), kb = Integer.getInteger("fileKb", 4096);
        var file = Files.createTempFile("pump", ".txt");
        var line = "abcdefghijklmnopqrstuvwxyz0123456789 abcdefghijklmnopqrstuvwxyz0123456789\r\n";
        var sb = new StringBuilder();
        while (sb.length() < kb * 1024) sb.append(line);
        Files.writeString(file, sb);
        long size = Files.size(file);
        var sizes = new ConcurrentHashMap<Long, LongAdder>();
        var errors = new ConcurrentHashMap<String, LongAdder>();
        var pool = Executors.newFixedThreadPool(threads);
        var latch = new CountDownLatch(procs);
        for (int i = 0; i < procs; i++) {
            pool.execute(() -> {
                try {
                    var out = new ByteArrayOutputStream();
                    var executor = DefaultExecutor.builder().get();
                    executor.setStreamHandler(new PumpStreamHandler(out, null));
                    executor.execute(new CommandLine("cmd").addArgument("/c").addArgument("type").addArgument(file.toString(), false));
                    sizes.computeIfAbsent((long) out.size(), k -> new LongAdder()).increment();
                } catch (Exception e) {
                    errors.computeIfAbsent(e.getClass().getSimpleName(), k -> new LongAdder()).increment();
                } finally {
                    latch.countDown();
                }
            });
        }
        latch.await(300, TimeUnit.SECONDS);
        pool.shutdownNow();
        var shown = new TreeMap<Long, Long>();
        sizes.forEach((k, v) -> shown.put(k, v.sum()));
        var err = new TreeMap<String, Long>();
        errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT " + procs + " processes, " + threads + " at a time, file " + size + " bytes: captured sizes -> processes " + shown + ", errors " + err);
        Files.deleteIfExists(file);
        System.exit(0);
    }
}
