package com.example.regressions.thrift;

import org.apache.thrift.server.TServer;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.FailOn;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Shared settings for the tests that pin one async-findings defect each (label {@code async-finding}).
 * Each test runs the buggy library under {@link se.deversity.asynctest.AsyncTestRunner}, asserts the
 * failure its report describes, and has a twin that stays green, so it cannot pass on a run that
 * never reached the defect.
 *
 * <p>Every server binds a loopback port the operating system picks, and runs {@code serve()} on a
 * daemon thread of its own, which a test stops and joins with a bound, so a {@code serve()} that
 * never returns cannot hold the JVM. Thrift 0.25.0 brings only {@code slf4j-api} for logging and
 * contacts no host but the loopback servers the tests start.
 */
final class Runs {

    private Runs() { /* static helpers */ }

    /** Platform workers, every detector on, findings reported and never fatal. */
    static AsyncTestConfig.Builder config(int threads, int invocations) {
        return AsyncTestConfig.builder().threads(threads).invocations(invocations)
                .useVirtualThreads(false).timeoutMs(240_000).licenseMockMode(true)
                .failOn(FailOn.NONE).detectAll(true);
    }

    /** Every throwable in the cause chain, one per line, so an assertion can search all of them. */
    static String causeChain(Throwable thrown) {
        StringBuilder all = new StringBuilder();
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            all.append(t).append('\n');
            for (Throwable s : t.getSuppressed()) {
                all.append(causeChain(s));
            }
        }
        return all.toString();
    }

    /** Starts {@code serve} on a daemon thread in {@code group}, so the threads it starts join that group. */
    static Thread serve(ThreadGroup group, Runnable serve) {
        Thread t = new Thread(group, serve, "serve");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** Waits up to 10 s for the server to report that it serves. */
    static void awaitServing(TServer server) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!server.isServing()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("the server did not start serving in 10 s");
            }
            Thread.sleep(5);
        }
    }

    /** The live threads of {@code group} other than {@code except}. */
    static List<Thread> liveThreads(ThreadGroup group, Thread except) {
        Thread[] all = new Thread[group.activeCount() + 16];
        int n = group.enumerate(all, true);
        List<Thread> live = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (all[i] != except && all[i].isAlive()) {
                live.add(all[i]);
            }
        }
        return live;
    }

    /** Waits up to {@code millis} for every thread of {@code group} but {@code except} to end; returns those left. */
    static List<Thread> awaitNoThreads(ThreadGroup group, Thread except, long millis) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        List<Thread> left = liveThreads(group, except);
        while (!left.isEmpty() && System.nanoTime() < end) {
            Thread.sleep(20);
            left = liveThreads(group, except);
        }
        return left;
    }
}
