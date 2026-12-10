package com.example.regressions.usefulness;

import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.Preset;

import java.util.Queue;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The runner every async-findings regression build puts its bodies under (#2083), so the
 * usefulness comparison (#1936) can run the same body, with the same check, under another runner.
 * Compiled into each build under {@code async-findings/regressions/} as a test source, by
 * {@code build-helper-maven-plugin}, so the builds stay independent and need nothing installed.
 *
 * <p>{@code -Dasyncfindings.mode} picks the runner: {@code library} (unset, what each test pins),
 * {@code single} (one thread), {@code plain} (the threaded test a user would write without this
 * library) or {@code defaults} (what a new {@code @AsyncTest} gets). The same switch as corpus-eval's
 * {@code LibraryDefectRuns}, whose plain runner this one copies.
 */
public final class Usefulness {

    private Usefulness() { /* static helpers */ }

    /** Which runner {@link #run} puts a body under; unset is the library as the tests pin it. */
    public static final String MODE = System.getProperty("asyncfindings.mode", "library");

    /** The current round's meeting in {@code plain} mode; {@code null} in every other mode. */
    private static volatile CyclicBarrier plainMeeting;

    /**
     * Runs {@code body} under the runner {@link #MODE} names. Every mode keeps the config's thread
     * count (except {@code single}), round count and timeout, and none fails on a finding, so the
     * test's own assertion decides what was caught. {@code plain} returns no findings: without the
     * library nothing reports one. With the mode unset this is {@link AsyncTestRunner#run}.
     *
     * @param config the run's settings, as the test pins them
     * @param body   the body each worker runs each round
     * @return what the run found
     * @throws Throwable what the run threw
     */
    public static AsyncFindings run(AsyncTestConfig config, AsyncTestRunner.Body body) throws Throwable {
        return switch (MODE) {
            case "library" -> AsyncTestRunner.run(config, body);
            case "single" -> AsyncTestRunner.run(sameRounds(config).threads(1).detectAll(config.detectAll)
                    .useVirtualThreads(config.useVirtualThreads).build(), body);
            case "defaults" -> AsyncTestRunner.run(sameRounds(config)
                    .preset((Preset) AsyncTest.class.getMethod("preset").getDefaultValue())
                    .useVirtualThreads((Boolean) AsyncTest.class.getMethod("useVirtualThreads").getDefaultValue())
                    .build(), body);
            case "plain" -> plain(config.threads, config.invocations, config.timeoutMs, body);
            default -> throw new IllegalArgumentException("asyncfindings.mode=" + MODE
                    + ": expected library, single, plain or defaults");
        };
    }

    private static AsyncTestConfig.Builder sameRounds(AsyncTestConfig config) {
        return AsyncTestConfig.builder().threads(config.threads).invocations(config.invocations)
                .timeoutMs(config.timeoutMs).licenseMockMode(true).failOn(FailOn.NONE);
    }

    /**
     * Holds the calling worker until every worker of its round arrives: the library's
     * {@link AsyncTestContext#rendezvous()}, or in {@code plain} mode the round's own barrier.
     */
    public static void meet() {
        CyclicBarrier meeting = plainMeeting;
        if (meeting == null) {
            AsyncTestContext.rendezvous();
            return;
        }
        try {
            meeting.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for the round's peers", e);
        } catch (BrokenBarrierException e) {
            throw new IllegalStateException("a peer failed before the meeting", e);
        }
    }

    // plain-runner-start: the threaded test a user writes without this library (#1936)
    private static AsyncFindings plain(int threads, int rounds, long timeoutMs, AsyncTestRunner.Body body)
            throws Throwable {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int round = 0; round < rounds; round++) {
                CountDownLatch start = new CountDownLatch(1);
                CountDownLatch done = new CountDownLatch(threads);
                CyclicBarrier meeting = new CyclicBarrier(threads);
                plainMeeting = meeting;
                Queue<Throwable> failures = new ConcurrentLinkedQueue<>();
                for (int t = 0; t < threads; t++) {
                    pool.execute(() -> {
                        try {
                            start.await();
                            body.run();
                        } catch (Throwable failure) {
                            failures.add(failure);
                            meeting.reset(); // a peer waiting to meet this worker would wait forever
                        } finally {
                            done.countDown();
                        }
                    });
                }
                start.countDown();
                if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                    throw new TimeoutException("round " + round + " did not finish in " + timeoutMs + " ms");
                }
                Throwable first = failures.poll();
                if (first != null) {
                    failures.forEach(first::addSuppressed);
                    throw first;
                }
            }
        } finally {
            plainMeeting = null;
            pool.shutdownNow();
        }
        return new AsyncFindings();
    }
    // plain-runner-end
}
