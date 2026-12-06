package com.example;

import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.apache.commons.exec.CommandLine;
import org.apache.commons.exec.DefaultExecutor;
import org.apache.commons.exec.ExecuteResultHandler;
import org.apache.commons.exec.ExecuteWatchdog;
import org.apache.commons.exec.ExecuteException;

/**
 * Asynchronous child processes (about 1 s each: ping -n 2) with a watchdog timeout set at {@code -Dtimeout} ms. For
 * every process exactly one of onProcessComplete or onProcessFailed must run, and the watchdog must say it killed the
 * process only if the process did not finish normally. Counts violations. {@code -Dprocs=200 -Dthreads=16 -Dtimeout=1000}
 */
public final class Watchdogs {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Integer.getInteger("procs", 200), Integer.getInteger("threads", 16), Long.getLong("timeout", 1000)));
        System.exit(0);
    }

    public static String run(int procs, int threads, long timeoutMs) throws Exception {
        var outcomes = new ConcurrentHashMap<String, LongAdder>();
        var twice = new LongAdder();
        var never = new LongAdder();
        var killedButCompleted = new LongAdder();
        var latch = new CountDownLatch(procs);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        for (int i = 0; i < procs; i++) {
            pool.execute(() -> {
                var calls = new AtomicInteger();
                var done = new CountDownLatch(1);
                try {
                    var watchdog = ExecuteWatchdog.builder().setTimeout(Duration.ofMillis(timeoutMs)).get();
                    var executor = DefaultExecutor.builder().get();
                    executor.setWatchdog(watchdog);
                    var cmd = new CommandLine("ping").addArgument("-n").addArgument("2").addArgument("127.0.0.1");
                    executor.execute(cmd, new ExecuteResultHandler() {
                        @Override
                        public void onProcessComplete(int exitValue) {
                            calls.incrementAndGet();
                            outcomes.computeIfAbsent("complete exit " + exitValue + (watchdog.killedProcess() ? " killedProcess=true" : ""), k -> new LongAdder()).increment();
                            if (watchdog.killedProcess()) killedButCompleted.increment();
                            done.countDown();
                        }

                        @Override
                        public void onProcessFailed(ExecuteException e) {
                            calls.incrementAndGet();
                            outcomes.computeIfAbsent("failed " + (watchdog.killedProcess() ? "killedProcess=true" : "killedProcess=false"), k -> new LongAdder()).increment();
                            done.countDown();
                        }
                    });
                    if (!done.await(30, TimeUnit.SECONDS)) never.increment();
                    Thread.sleep(50);
                    if (calls.get() > 1) twice.increment();
                } catch (Exception e) {
                    outcomes.computeIfAbsent("exception " + e.getClass().getSimpleName(), k -> new LongAdder()).increment();
                } finally {
                    latch.countDown();
                }
            });
        }
        latch.await(600, TimeUnit.SECONDS);
        pool.shutdownNow();
        var shown = new TreeMap<String, Long>();
        outcomes.forEach((k, v) -> shown.put(k, v.sum()));
        return procs + " processes, " + threads + " at a time, watchdog " + timeoutMs + " ms: " + shown + ", handler called twice " + twice + ", no callback in 30 s " + never + ", complete although killedProcess " + killedButCompleted;
    }
}
