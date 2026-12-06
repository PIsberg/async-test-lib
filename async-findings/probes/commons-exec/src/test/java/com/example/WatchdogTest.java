package com.example;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.apache.commons.exec.CommandLine;
import org.apache.commons.exec.DefaultExecutor;
import org.apache.commons.exec.ExecuteException;
import org.apache.commons.exec.ExecuteResultHandler;
import org.apache.commons.exec.ExecuteWatchdog;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers each run a one second child process with a watchdog at 1.03 s. No assertion; callbacks counted. */
class WatchdogTest {
    static final ConcurrentHashMap<String, LongAdder> outcomes = new ConcurrentHashMap<>();
    static final LongAdder twice = new LongAdder();

    @AsyncTest(threads = 8, invocations = 20, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void runWithWatchdog() throws Exception {
        var calls = new AtomicInteger();
        var done = new CountDownLatch(1);
        var watchdog = ExecuteWatchdog.builder().setTimeout(Duration.ofMillis(1030)).get();
        var executor = DefaultExecutor.builder().get();
        executor.setWatchdog(watchdog);
        executor.execute(new CommandLine("ping").addArgument("-n").addArgument("2").addArgument("127.0.0.1"), new ExecuteResultHandler() {
            @Override
            public void onProcessComplete(int exitValue) {
                calls.incrementAndGet();
                outcomes.computeIfAbsent("complete", k -> new LongAdder()).increment();
                done.countDown();
            }

            @Override
            public void onProcessFailed(ExecuteException e) {
                calls.incrementAndGet();
                outcomes.computeIfAbsent("failed", k -> new LongAdder()).increment();
                done.countDown();
            }
        });
        done.await(30, TimeUnit.SECONDS);
        Thread.sleep(30);
        if (calls.get() != 1) twice.increment();
    }

    @AfterAll
    static void report() {
        System.out.println("RESULT outcomes " + new java.util.TreeMap<>(outcomes) + ", not exactly one callback " + twice);
    }
}
