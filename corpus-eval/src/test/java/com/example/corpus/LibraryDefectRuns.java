package com.example.corpus;

import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.Preset;
import se.deversity.asynctest.report.Violation;

import java.util.List;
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
 * Shared settings and readers for the tests that pin one async-findings defect each (label
 * {@code async-finding} on GitHub). Each such test runs the buggy library under
 * {@link se.deversity.asynctest.AsyncTestRunner} and asserts the failure the report describes,
 * beside a twin that stays green, so the test cannot pass on a run that never raced.
 *
 * <p>Every such test runs its body through {@link #run} and meets its peers with {@link #meet}, so
 * the usefulness comparison (#1936, {@code async-findings/usefulness-compare.sh}) can put the same
 * body under another runner with {@code -Dasyncfindings.mode}: {@code library} (unset, what the
 * tests pin), {@code single} (one thread), {@code plain} (the threaded test a user would write
 * without this library) or {@code defaults} (what a new {@code @AsyncTest} gets). The replay
 * measurement (#1943, {@code async-findings/replay-compare.sh}) sets {@code controlled} (the
 * pinned settings under a controlled schedule), {@code replay} (the same, every round on
 * {@link #replaySeed}) and {@code runseed} (the same, the run on {@link #runSeed}) between methods; every test takes its builder from {@link #builder} or
 * {@link #config} so all three reach it.
 */
final class LibraryDefectRuns {

    private LibraryDefectRuns() { /* static helpers */ }

    /**
     * Which runner {@link #run} puts a body under (#1936); unset is the library as the tests pin it.
     * Only the replay measurement changes it, between test methods (#1943).
     */
    static volatile String mode = System.getProperty("asyncfindings.mode", "library");

    /** The seed every round of a {@code replay} run uses (#1943). */
    static volatile long replaySeed;

    /** The seed a {@code runseed} run draws its rounds' seeds from (#2216). */
    static volatile long runSeed;

    /** Whether {@link #run} counts bodies; only the usefulness comparison turns it on (#2083). */
    static volatile boolean counting;

    /**
     * One test method's count. {@link #resetCount} swaps in a new one, and each run keeps the one it
     * started with, so a body of an earlier method that throws late cannot change the next count.
     */
    private static final class Count {
        final AtomicLong bodies = new AtomicLong();
        final AtomicLong atFirstThrow = new AtomicLong();
        volatile String firstThrow = "";
        /** Runs started, so the first throw can say which run it came from (#1943). */
        final java.util.concurrent.atomic.AtomicInteger runs = new java.util.concurrent.atomic.AtomicInteger();
        volatile int throwRun = -1;
        volatile long throwRound = -1;
    }

    private static volatile Count count = new Count();

    /**
     * {@return the rounds of a race that nothing in the body forces}: {@code compared} in the usefulness
     * comparison, whose tables were measured with that many, and 3,000 for the pinned test. A run ends at its
     * first failure, so the extra ones cost time only when the race is late. The faster the library, the later it
     * is: since a suite no longer makes the stamps grow (#2342), 300 rounds missed one in 3 of 17 CI jobs (#2351).
     */
    static int roundsUntilItRaces(int compared) {
        return counting ? compared : 3000;
    }

    /** Starts a new count, before the next test method. */
    static void resetCount() {
        count = new Count();
    }

    /**
     * {@return the bodies started by the time the first body threw, or every body started when none
     * threw}: the bodies a defect's test needed to catch its defect, since a check made after the run
     * sees all of them. A test that runs more than once counts every run.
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

    /** {@return which of the method's runs the first body threw in, from 0, or -1 when none threw} */
    static int failingRun() {
        return count.throwRun;
    }

    /**
     * {@return the round of {@link #failingRun} the first body threw in, from 0, or -1 when none
     * threw}: the bodies that run had started, less one, over its thread count, which holds while
     * one round's bodies all start before the next round's, as the runner's barrier makes them (#1943)
     */
    static long failingRound() {
        return count.throwRound;
    }

    private static AsyncTestRunner.Body counted(AsyncTestRunner.Body body, int threads) {
        if (!counting) {
            return body;
        }
        Count c = count;
        int run = c.runs.getAndIncrement();
        AtomicLong started = new AtomicLong();
        return () -> {
            c.bodies.incrementAndGet();
            started.incrementAndGet();
            try {
                body.run();
            } catch (Throwable failure) {
                // Every body started by now counts, not the thrower's own place among them.
                if (c.atFirstThrow.compareAndSet(0, c.bodies.get())) {
                    c.firstThrow = String.valueOf(failure).lines().findFirst().orElse("");
                    c.throwRun = run;
                    c.throwRound = (started.get() - 1) / threads;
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
     * Runs {@code body} under the runner {@link #mode} names. Every mode keeps the config's thread
     * count (except {@code single}), round count and timeout, and none fails on a finding, so the
     * test's own assertion decides what was caught. {@code plain} returns no findings: without the
     * library nothing reports one.
     */
    static AsyncFindings run(AsyncTestConfig config, AsyncTestRunner.Body test) throws Throwable {
        int threads = "single".equals(mode) ? 1 : config.threads;
        draws = new Draws(threads);
        AsyncTestRunner.Body body = counted(test, threads);
        return switch (mode) {
            case "library", "controlled", "replay", "runseed" -> AsyncTestRunner.run(config, body);
            case "single" -> AsyncTestRunner.run(sameRounds(config).threads(1).detectAll(config.detectAll)
                    .useVirtualThreads(config.useVirtualThreads).build(), body);
            case "defaults" -> AsyncTestRunner.run(sameRounds(config)
                    .preset((Preset) AsyncTest.class.getMethod("preset").getDefaultValue())
                    .useVirtualThreads((Boolean) AsyncTest.class.getMethod("useVirtualThreads").getDefaultValue())
                    .build(), body);
            case "plain" -> plain(config.threads, config.invocations, config.timeoutMs, body);
            default -> throw new IllegalArgumentException("asyncfindings.mode=" + mode
                    + ": expected library, single, plain, defaults, controlled, replay or runseed");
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
    static void meet() {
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

    /**
     * Platform workers, every detector on (the builder alone starts from deadlock
     * detection only), findings reported and
     * never fatal, so a test can assert either the body's failure or a detector's finding. The
     * timeout is {@link #timeoutMs()}: a run that timed out tells the usefulness page nothing about
     * whether the defect was caught (Liquibase under the schedule: 103 s against 28 s, #2107).
     */
    static AsyncTestConfig.Builder config(int threads, int invocations) {
        return builder().threads(threads).invocations(invocations)
                .useVirtualThreads(false).timeoutMs(timeoutMs()).licenseMockMode(true)
                .failOn(FailOn.NONE).detectAll(true);
    }

    /**
     * {@return a defect test's run timeout}: 120 s, or 480 s under a controlled schedule, where a body
     * in heavily woven code runs several times slower one worker at a time (#2107). Every defect test
     * that sets its own config takes it from here, so the {@code controlled}, {@code replay} and
     * {@code runseed} modes give all of them the longer one.
     */
    static long timeoutMs() {
        return List.of("controlled", "replay", "runseed").contains(mode) ? 480_000 : 120_000;
    }

    /**
     * A new config builder: {@link AsyncTestConfig#builder()}, under a controlled schedule in the
     * {@code controlled} and {@code replay} modes, with every round on {@link #replaySeed} in
     * {@code replay} (#1943), and drawn from {@link #runSeed} in {@code runseed} (#2216). A config cannot be copied into a builder, so the mode is applied here.
     */
    static AsyncTestConfig.Builder builder() {
        AsyncTestConfig.Builder b = AsyncTestConfig.builder();
        switch (mode) {
            case "controlled" -> b.controlledSchedule(true);
            case "replay" -> b.controlledSchedule(true).replaySeed(replaySeed);
            case "runseed" -> b.controlledSchedule(true).runSeed(runSeed);
            default -> { }
        }
        return b;
    }

    /** The draws of one run: its thread count, and how many of its bodies have drawn. */
    private static final class Draws {
        final int threads;
        final java.util.concurrent.atomic.AtomicInteger drawn = new java.util.concurrent.atomic.AtomicInteger();

        Draws(int threads) {
            this.threads = threads;
        }
    }

    private static volatile Draws draws = new Draws(1);

    /**
     * A random source for one body's choices that the round's replay seed decides (#1943). Call it
     * once, as the body's first statement: it numbers the run's bodies in the order they draw, so
     * each round's bodies are 0 to threads - 1 in that order, and under a controlled schedule that
     * order is the schedule's, so a replay of the seed draws what the failing round drew, which
     * {@code ThreadLocalRandom} never does. Outside a round, where there is no seed (the
     * {@code plain} mode), each body draws at random.
     */
    static java.util.SplittableRandom random() {
        long seed = AsyncTestContext.replaySeed();
        if (seed == 0L) {
            return new java.util.SplittableRandom(java.util.concurrent.ThreadLocalRandom.current().nextLong());
        }
        Draws d = draws;
        int body = d.drawn.getAndIncrement() % d.threads;
        return new java.util.SplittableRandom(Long.rotateLeft(seed, 17) ^ (body + 1) * 0xBF58476D1CE4E5B9L);
    }

    /** Every throwable in the cause chain, one per line, so an assertion can search all of them. */
    static String causeChain(Throwable thrown) {
        StringBuilder all = new StringBuilder();
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            all.append(t).append('\n');
        }
        return all.toString();
    }

    /** The interrupt-handling findings (InterruptMonitor and InterruptSwallowingDetector). */
    static List<Violation> interruptFindings(AsyncFindings findings) {
        return findings.violations().stream()
                .filter(v -> v.detector().toLowerCase(java.util.Locale.ROOT).contains("interrupt"))
                .toList();
    }

    /**
     * Every finding, from any detector, whose message, sites or attributes contain {@code text},
     * such as a class or field name: detectors put what they saw in one of the three.
     */
    static List<Violation> findingsNaming(AsyncFindings findings, String text) {
        return findings.violations().stream()
                .filter(v -> String.valueOf(v).contains(text)) // message, sites and attributes
                .toList();
    }

    /**
     * Whether any interrupt finding names {@code site}, a class and method such as {@code Foo.bar}.
     * The message is the report's heading; the sites are in its {@code report} attribute.
     */
    static boolean interruptFindingNames(AsyncFindings findings, String site) {
        return interruptFindings(findings).stream()
                .anyMatch(v -> v.message().contains(site) || String.valueOf(v.attributes().get("report")).contains(site));
    }
}
