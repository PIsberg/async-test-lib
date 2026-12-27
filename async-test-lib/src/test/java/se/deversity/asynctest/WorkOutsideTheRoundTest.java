package se.deversity.asynctest;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;
import se.deversity.asynctest.runner.ConcurrencyRunner;
import se.deversity.asynctest.telemetry.ControlledSchedule;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Work a controlled round does not control is counted when it starts (#2297). A task of a scheduler or
 * a batch, or a stage of a future, runs on a pool thread beside the workers, as the machine has it, and
 * when it was done before anyone waited for it no worker escaped: the runner offered a seed for replay
 * that need not replay. A completion service and a fork/join pool need the agent, whose
 * {@code ControlledScheduleOutsideWorkWeavingTest} has them.
 *
 * <p>The bodies make the woven calls by hand, as {@code ControlledScheduleTaskTest}'s do, and wait for
 * the work in a loop of their own: one worker that never blocks is never counted as escaped, so
 * {@code outside=} is all there is to see.
 */
@Timeout(120)
class WorkOutsideTheRoundTest {

    private ch.qos.logback.classic.Logger runnerLog;
    private ListAppender<ILoggingEvent> appender;
    private Level previousLevel;

    @BeforeEach
    void captureRunnerLog() {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        runnerLog = context.getLogger(ConcurrencyRunner.class);
        previousLevel = runnerLog.getLevel();
        runnerLog.setLevel(Level.DEBUG);
        appender = new ListAppender<>();
        appender.setContext(context);
        appender.start();
        runnerLog.addAppender(appender);
    }

    @AfterEach
    void restore() {
        runnerLog.detachAppender(appender);
        appender.stop();
        runnerLog.setLevel(previousLevel);
    }

    /** What the runner said of each round of a run of {@code body}, one worker each. */
    private List<String> rounds(int rounds, AsyncTestRunner.Body body) throws Throwable {
        appender.list.clear();
        AsyncTestRunner.run(AsyncTestConfig.builder().threads(1).invocations(rounds).replaySeed(5L)
                .controlledSchedule(true).timeoutMs(60_000).licenseMockMode(true).build(), body);
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.startsWith("runner.schedule.round")).toList();
    }

    private void assertOutside(int expected, AsyncTestRunner.Body body) throws Throwable {
        List<String> rounds = rounds(1, body);
        assertEquals(1, rounds.size(), rounds.toString());
        assertTrue(rounds.get(0).contains("escapes=0 ") && rounds.get(0).endsWith("outside=" + expected),
                "expected escapes=0 and outside=" + expected + ": " + rounds);
    }

    /** Waits without blocking and without a scheduling point, so neither is what the round counts. */
    private static void spinUntil(java.util.function.BooleanSupplier done) {
        while (!done.getAsBoolean()) {
            Thread.onSpinWait();
        }
    }

    @Test
    void aScheduledTaskThatStartsInTheRoundIsCounted() throws Throwable {
        ScheduledExecutorService scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            assertOutside(1, () -> {
                Future<?> ran = AgentConcurrencyUtilHooks.schedule(scheduler, () -> { }, 0, TimeUnit.NANOSECONDS);
                spinUntil(ran::isDone);
            });
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void aTimeoutThatNeverFiresCostsTheRoundNothing() throws Throwable {
        ScheduledExecutorService scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            assertOutside(0, () -> AgentConcurrencyUtilHooks.schedule(scheduler, () -> { }, 1, TimeUnit.HOURS));
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void everyRunOfAPeriodicTaskIsCounted() throws Throwable {
        ScheduledExecutorService scheduler = new ScheduledThreadPoolExecutor(1);
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch stop = new CountDownLatch(1);
        try {
            assertOutside(3, () -> {
                AgentConcurrencyUtilHooks.scheduleAtFixedRate(scheduler, () -> {
                    if (runs.incrementAndGet() == 3) {
                        awaitUninterruptibly(stop); // the third run is the last while the round is open
                    }
                }, 0, 1, TimeUnit.NANOSECONDS);
                spinUntil(() -> runs.get() == 3);
            });
        } finally {
            stop.countDown();
            scheduler.shutdownNow();
        }
    }

    @Test
    void everyTaskOfABatchIsCounted() throws Throwable {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Callable<Object>> batch = List.of(() -> 1, () -> 2);
            assertOutside(2, () -> AgentConcurrencyUtilHooks.invokeAll(pool, batch));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aStageIsCountedOnAPoolThreadAndNotOnTheWorker() throws Throwable {
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            CompletableFuture<Object> done = CompletableFuture.completedFuture(1);
            assertOutside(1, () -> spinUntil(AgentConcurrencyUtilHooks.thenApplyAsync(done, v -> v, pool)::isDone));
            assertOutside(0, () -> AgentConcurrencyUtilHooks.thenApplyAsync(done, v -> v, Runnable::run));
        } finally {
            pool.shutdownNow();
        }
    }

    /** The round controls a task it adopted, so its start is no news, and nor is what it runs inline. */
    @Test
    void aSubmittedTaskIsTheRoundsOwn() throws Throwable {
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            assertOutside(0, () -> AgentConcurrencyUtilHooks.get(AgentConcurrencyUtilHooks.submit(pool,
                    (Callable<Object>) () -> AgentConcurrencyUtilHooks.thenApplyAsync(
                            CompletableFuture.completedFuture(1), v -> v, Runnable::run))));
        } finally {
            pool.shutdownNow();
        }
    }

    /** What runs inside work already counted, on its own thread, is part of it. */
    @Test
    void workInsideWorkIsCountedOnce() throws Throwable {
        ScheduledExecutorService scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            assertOutside(1, () -> spinUntil(AgentConcurrencyUtilHooks.schedule(scheduler,
                    () -> {
                        AgentConcurrencyUtilHooks.thenApplyAsync(CompletableFuture.completedFuture(1), v -> v, Runnable::run);
                    }, 0, TimeUnit.NANOSECONDS)::isDone));
        } finally {
            scheduler.shutdownNow();
        }
    }

    /** It races the round it starts in, whichever round handed it over. */
    @Test
    void aTaskIsCountedInTheRoundItStartsIn() throws Throwable {
        ScheduledExecutorService scheduler = new ScheduledThreadPoolExecutor(1);
        CountDownLatch secondRound = new CountDownLatch(1);
        AtomicInteger round = new AtomicInteger();
        AtomicInteger ran = new AtomicInteger();
        scheduler.execute(() -> awaitUninterruptibly(secondRound)); // not the run's: handed over before it
        try {
            List<String> rounds = rounds(2, () -> {
                if (round.incrementAndGet() == 1) {
                    AgentConcurrencyUtilHooks.schedule(scheduler, () -> {
                        ran.incrementAndGet();
                    }, 0, TimeUnit.NANOSECONDS);
                } else {
                    secondRound.countDown();
                    spinUntil(() -> ran.get() == 1);
                }
            });
            assertEquals(2, rounds.size(), rounds.toString());
            assertTrue(rounds.get(0).endsWith("outside=0"), "it had not started: " + rounds);
            assertTrue(rounds.get(1).endsWith("outside=1"), "it started beside this round's worker: " + rounds);
        } finally {
            secondRound.countDown();
            scheduler.shutdownNow();
        }
    }

    /** Runs two rounds, the second of which waits for what {@code firstRound} left behind to write. */
    private List<String> roundsWithWorkLeftOver(LeftOver firstRound, int writes) throws Throwable {
        CountDownLatch secondRound = new CountDownLatch(1);
        AtomicInteger round = new AtomicInteger();
        AtomicInteger written = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(1);
        try {
            List<String> rounds = rounds(2, () -> {
                if (round.incrementAndGet() == 1) {
                    firstRound.start(() -> {
                        started.countDown();
                        awaitUninterruptibly(secondRound);
                        for (int i = 0; i < writes; i++) {
                            ControlledSchedule.point(); // what a woven write does
                        }
                        written.set(1);
                    });
                    spinUntil(() -> started.getCount() == 0);
                } else {
                    secondRound.countDown();
                    spinUntil(() -> written.get() == 1);
                }
            });
            assertEquals(2, rounds.size(), rounds.toString());
            return rounds;
        } finally {
            secondRound.countDown();
        }
    }

    /** Hands a round's work to a thread, and does not wait for it. */
    @FunctionalInterface
    private interface LeftOver {
        void start(Runnable work) throws Exception;
    }

    /** Work left from the round before races this one too, once it does something the schedule would order (#2308). */
    @Test
    void workLeftOverIsCountedInTheRoundItReachesAPointIn() throws Throwable {
        ExecutorService pool = Executors.newFixedThreadPool(1);
        ScheduledExecutorService scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            List<String> task = roundsWithWorkLeftOver(work -> AgentConcurrencyUtilHooks.submit(pool, work), 3);
            assertTrue(task.get(0).endsWith("outside=0") && task.get(1).endsWith("outside=1"), "a task: " + task);
            List<String> scheduled = roundsWithWorkLeftOver(
                    work -> AgentConcurrencyUtilHooks.schedule(scheduler, work, 0, TimeUnit.NANOSECONDS), 3);
            assertTrue(scheduled.get(0).endsWith("outside=1") && scheduled.get(1).endsWith("outside=1"),
                    "a scheduled task races both: " + scheduled);
            List<String> thread = roundsWithWorkLeftOver(
                    work -> AgentThreadHooks.threadStart(new Thread(work, "left over")), 3);
            assertTrue(thread.get(0).endsWith("outside=0") && thread.get(1).endsWith("outside=1"), "a thread: " + thread);
        } finally {
            pool.shutdownNow();
            scheduler.shutdownNow();
        }
    }

    /** As a task is that ends its round with a {@code countDown()} and then only returns. */
    @Test
    void workLeftOverThatTouchesNothingCostsTheNextRoundNothing() throws Throwable {
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            List<String> rounds = roundsWithWorkLeftOver(work -> AgentConcurrencyUtilHooks.submit(pool, work), 0);
            assertTrue(rounds.get(1).endsWith("outside=0"), rounds.toString());
        } finally {
            pool.shutdownNow();
        }
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
