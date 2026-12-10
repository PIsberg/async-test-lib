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
import java.util.concurrent.atomic.AtomicLong;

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

    /** Whether {@link #run} counts bodies: only when the comparison records a run ({@link UsefulnessRecorder}). */
    static final boolean COUNTING = System.getProperty(UsefulnessRecorder.OUT) != null;

    /**
     * One test method's count. {@link #resetCount} swaps in a new one, and each run keeps the one it
     * started with, so a body of an earlier method that throws late cannot change the next count.
     */
    private static final class Count {
        final AtomicLong bodies = new AtomicLong();
        final AtomicLong atFirstThrow = new AtomicLong();
        volatile String firstThrow = "";
    }

    private static volatile Count count = new Count();

    /** Starts a new count, before the next test method. */
    static void resetCount() {
        count = new Count();
    }

    /**
     * {@return the bodies started by the time the first body threw, or every body started when none
     * threw}: the bodies a defect's test needed to catch its defect. A test that runs more than once
     * counts every run.
     */
    static long bodiesToFailure() {
        Count c = count;
        long first = c.atFirstThrow.get();
        return first > 0 ? first : c.bodies.get();
    }

    /** {@return the first line of what the first body threw, or empty when none threw} */
    static String firstThrow() {
        return count.firstThrow;
    }

    private static AsyncTestRunner.Body counted(AsyncTestRunner.Body body) {
        if (!COUNTING) {
            return body;
        }
        Count c = count;
        return () -> {
            c.bodies.incrementAndGet();
            try {
                body.run();
            } catch (Throwable failure) {
                // Every body started by now counts, not the thrower's own place among them.
                if (c.atFirstThrow.compareAndSet(0, c.bodies.get())) {
                    c.firstThrow = String.valueOf(failure).lines().findFirst().orElse("");
                }
                throw failure;
            }
        };
    }

    /**
     * The round's meeting, set only on a plain-mode worker while it runs a body, and {@code null} on
     * every other thread: a worker a timed-out run left behind keeps its own round's meeting and
     * never joins the next run's.
     */
    private static final ThreadLocal<CyclicBarrier> PLAIN_MEETING = new ThreadLocal<>();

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
    public static AsyncFindings run(AsyncTestConfig config, AsyncTestRunner.Body test) throws Throwable {
        AsyncTestRunner.Body body = counted(test);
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
        CyclicBarrier meeting = PLAIN_MEETING.get();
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
    static AsyncFindings plain(int threads, int rounds, long timeoutMs, AsyncTestRunner.Body body)
            throws Throwable {
        ExecutorService pool = Executors.newFixedThreadPool(threads, task -> {
            Thread worker = new Thread(task);
            worker.setDaemon(true); // one stuck past shutdownNow() must not hold the JVM open
            return worker;
        });
        try {
            for (int round = 0; round < rounds; round++) {
                CountDownLatch start = new CountDownLatch(1);
                CountDownLatch done = new CountDownLatch(threads);
                CyclicBarrier meeting = new CyclicBarrier(threads);
                Queue<Throwable> failures = new ConcurrentLinkedQueue<>();
                for (int t = 0; t < threads; t++) {
                    pool.execute(() -> {
                        PLAIN_MEETING.set(meeting);
                        try {
                            start.await();
                            body.run();
                        } catch (Throwable failure) {
                            failures.add(failure);
                            breakForGood(meeting); // a peer meeting this worker would wait out the round
                        } finally {
                            PLAIN_MEETING.remove();
                            done.countDown();
                        }
                    });
                }
                start.countDown();
                boolean finished = done.await(timeoutMs, TimeUnit.MILLISECONDS);
                Throwable first = failures.poll();
                if (!finished) {
                    TimeoutException timeout = new TimeoutException(
                            "round " + round + " did not finish in " + timeoutMs + " ms");
                    if (first == null) {
                        throw timeout;
                    }
                    first.addSuppressed(timeout); // what a worker's check saw outranks the hang it caused
                }
                if (first != null) {
                    failures.forEach(first::addSuppressed);
                    throw first;
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return new AsyncFindings();
    }

    /**
     * Fails every peer that meets this worker for the rest of the round, as the library's rendezvous
     * does when a worker fails. {@code reset()} breaks the peers already waiting, so none runs on as
     * if they had met, but leaves a fresh barrier for a peer arriving later, which would wait for
     * this worker until the round timed out. A zero-timeout await then breaks the barrier and it
     * stays broken; if every peer had arrived again in between, that await completes their meeting
     * instead, and the next one breaks it.
     */
    private static void breakForGood(CyclicBarrier meeting) {
        meeting.reset();
        while (meeting.getParties() > 1 && !meeting.isBroken()) {
            try {
                meeting.await(0, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // await broke the barrier before throwing
                return;
            } catch (BrokenBarrierException | TimeoutException e) {
                // broken now, which is the point
            }
        }
    }
    // plain-runner-end
}
