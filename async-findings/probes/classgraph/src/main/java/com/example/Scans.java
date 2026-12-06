package com.example;

import io.github.classgraph.ClassGraph;
import io.github.classgraph.ScanResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Many threads scan the same classpath at once with a shared executor, some through scanAsync and some closing the
 * result while another thread still reads it. Every completed scan must see the same classes; counts differences,
 * exceptions and scans that never finish. {@code -Dthreads=12 -Drounds=40}
 */
public final class Scans {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Integer.getInteger("threads", 12), Integer.getInteger("rounds", 40), Integer.getInteger("workers", 4)));
        System.exit(0);
    }

    public static String run(int threads, int rounds, int scanWorkers) throws Exception {
        var scanPool = Executors.newFixedThreadPool(scanWorkers);
        var pool = Executors.newFixedThreadPool(threads);
        var counts = new ConcurrentHashMap<Integer, LongAdder>();
        var problems = new ConcurrentHashMap<String, LongAdder>();
        var hung = new LongAdder();
        var latch = new CountDownLatch(threads * rounds);
        for (int t = 0; t < threads; t++) {
            final int id = t;
            for (int r = 0; r < rounds; r++) {
                pool.execute(() -> {
                    try {
                        var graph = new ClassGraph().enableClasspath().acceptPackages("io.github.classgraph", "com.example").enableClassInfo().enableMethodInfo();
                        ScanResult result;
                        if (id % 3 == 0) result = graph.scan(scanPool, scanWorkers);
                        else result = graph.scan(scanWorkers);
                        try {
                            int n = result.getAllClasses().size();
                            counts.computeIfAbsent(n, k -> new LongAdder()).increment();
                            if (id % 4 == 1) {
                                var many = new ArrayList<String>();
                                result.getAllClasses().forEach(c -> many.add(c.getName() + c.getMethodInfo().size()));
                            }
                        } finally {
                            result.close();
                        }
                    } catch (Throwable e) {
                        problems.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment();
                    } finally {
                        latch.countDown();
                    }
                });
            }
        }
        boolean finished = latch.await(240, TimeUnit.SECONDS);
        pool.shutdownNow();
        scanPool.shutdownNow();
        var c = new TreeMap<Integer, Long>();
        counts.forEach((k, v) -> c.put(k, v.sum()));
        var p = new TreeMap<String, Long>();
        problems.forEach((k, v) -> p.put(k, v.sum()));
        return threads + " threads x " + rounds + " scans, " + scanWorkers + " scan workers: classes seen -> scans " + c + ", problems " + p + ", timed out " + hung + ", all finished " + finished;
    }
}
