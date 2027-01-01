package se.deversity.asynctest.agent;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.agentfixture.OutsideWorkBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Timer;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A controlled run whose worker raced work the schedule does not control does not offer its seed as
 * one that replays, in unmodified code (#2297). The woven half of {@code WorkOutsideTheRoundTest}.
 *
 * <p>Its own class because {@code selfAttach} is once per JVM and {@code forkEvery=1} gives each
 * test class its own.
 */
@Tag("e2e")
@Timeout(300)
class ControlledScheduleOutsideWorkWeavingTest {

    private Logger runnerLog;
    private ListAppender<ILoggingEvent> appender;
    private Level previousLevel;

    @BeforeAll
    static void attachWithFieldAndCollectionWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true,collections=true");
    }

    @AfterAll
    static void stopRegistry() {
        TelemetryRegistry.stop();
    }

    @BeforeEach
    void captureRunnerLog() {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        runnerLog = context.getLogger("se.deversity.asynctest.runner.ConcurrencyRunner");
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

    private static void run(AsyncTestRunner.Body body) throws Throwable {
        AsyncTestRunner.run(config(1), body);
    }

    private static AsyncTestConfig config(int rounds) {
        return AsyncTestConfig.builder().threads(1).invocations(rounds).replaySeed(7L)
                .controlledSchedule(true).timeoutMs(60_000).licenseMockMode(true).build();
    }

    private List<String> rounds() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.startsWith("runner.schedule.round")).toList();
    }

    private void assertOutside(int expected) {
        List<String> rounds = rounds();
        assertEquals(1, rounds.size(), rounds.toString());
        assertTrue(rounds.get(0).contains("escapes=0 ") && rounds.get(0).endsWith("outside=" + expected),
                "expected escapes=0 and outside=" + expected + ": " + rounds);
    }

    private static String printedByAFailing(AsyncTestRunner.Body body) {
        PrintStream err = System.err;
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        System.setErr(new PrintStream(said, true, StandardCharsets.UTF_8));
        try {
            assertThrows(AssertionError.class, () -> run(body));
        } finally {
            System.setErr(err);
        }
        return said.toString(StandardCharsets.UTF_8);
    }

    @Test
    void aSeedIsNotOfferedForReplayWhenTheWorkerRacedAScheduledTask() {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        String printed;
        try {
            printed = printedByAFailing(() -> new OutsideWorkBean().readsWhatAScheduledTaskWrote(scheduler));
        } finally {
            scheduler.shutdownNow();
        }
        assertOutside(1);
        assertTrue(printed.contains("replaySeed=7L") && printed.contains("1 time(s) work started on a thread the schedule does not control")
                && printed.contains("may interleave differently"), printed);
        assertFalse(printed.contains("to replay this interleaving"), printed);
    }

    @Test
    void aTaskOfACompletionServiceIsCounted() throws Throwable {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            run(() -> new OutsideWorkBean().racesACompletionService(pool));
        } finally {
            pool.shutdownNow();
        }
        assertOutside(1);
    }

    @Test
    void aForkJoinTaskIsCounted() throws Throwable {
        ForkJoinPool pool = new ForkJoinPool(1);
        try {
            run(() -> new OutsideWorkBean().racesAForkJoinTask(pool));
        } finally {
            pool.shutdownNow();
        }
        assertOutside(1);
    }

    @Test
    void aTimerTaskIsCounted() throws Throwable {
        Timer timer = new Timer(true);
        try {
            run(() -> new OutsideWorkBean().racesATimerTask(timer));
        } finally {
            timer.cancel();
        }
        assertOutside(1);
    }

    /** The task began in the first round, and writes a woven field beside the second one's worker (#2308). */
    @Test
    void aTaskLeftOverFromTheRoundBeforeIsCounted() throws Throwable {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        CountDownLatch begun = new CountDownLatch(1);
        CountDownLatch secondRound = new CountDownLatch(1);
        AtomicInteger round = new AtomicInteger();
        OutsideWorkBean bean = new OutsideWorkBean();
        try {
            AsyncTestRunner.run(config(2), () -> {
                if (round.incrementAndGet() == 1) {
                    bean.leavesATaskBehind(pool, () -> {
                        begun.countDown();
                        await(secondRound);
                    });
                    await(begun);
                } else {
                    secondRound.countDown();
                    bean.meetsWhatWasLeftBehind();
                }
            });
        } finally {
            secondRound.countDown();
            pool.shutdownNow();
        }
        List<String> rounds = rounds();
        assertEquals(2, rounds.size(), rounds.toString());
        assertTrue(rounds.get(0).endsWith("outside=0") && rounds.get(1).endsWith("outside=1"), rounds.toString());
    }

    /** An executor of a library: the hooks hand it the task as it is, since it may look at it (#2313). */
    @Test
    void aTaskOfALibrarysEventLoopIsCounted() throws Throwable {
        try (EventLoop loop = new EventLoop()) {
            run(() -> new OutsideWorkBean().racesAnEventLoop(loop));
        }
        assertOutside(1);
    }

    @Test
    void aTaskSubmittedToALibrarysEventLoopIsCounted() throws Throwable {
        try (EventLoop loop = new EventLoop()) {
            run(() -> new OutsideWorkBean().racesASubmittedTask(loop));
        }
        assertOutside(1);
    }

    /** Nothing tells whose such a task is, so the seed's line names the thread and leaves it to the reader (#2321). */
    @Test
    void theSeedsLineNamesTheThreadThatRanATaskOfTheJdksOwnClass() {
        String printed;
        try (EventLoop loop = new EventLoop()) {
            printed = printedByAFailing(() -> new OutsideWorkBean().readsWhatAFutureTaskWrote(loop));
        }
        assertNamesTheEventLoop(printed);
    }

    /** As above, for a task that code outside {@code includes=} handed over: this class is not woven. */
    @Test
    void theSeedsLineNamesTheThreadThatRanATaskUnwovenCodeHandedOver() {
        String printed;
        try (EventLoop loop = new EventLoop()) {
            printed = printedByAFailing(() -> {
                OutsideWorkBean bean = new OutsideWorkBean();
                loop.execute(bean::writes);
                bean.readsTheWrite();
            });
        }
        assertNamesTheEventLoop(printed);
    }

    private void assertNamesTheEventLoop(String printed) {
        assertOutside(0);
        assertTrue(printed.contains("replays this interleaving. The thread \"event-loop\" was in woven code meanwhile"), printed);
    }

    /** As {@link #aTaskLeftOverFromTheRoundBeforeIsCounted}, on a library's executor. */
    @Test
    void aTaskAnEventLoopHasLeftOverIsCounted() throws Throwable {
        CountDownLatch begun = new CountDownLatch(1);
        CountDownLatch secondRound = new CountDownLatch(1);
        AtomicInteger round = new AtomicInteger();
        OutsideWorkBean bean = new OutsideWorkBean();
        try (EventLoop loop = new EventLoop()) {
            AsyncTestRunner.run(config(2), () -> {
                if (round.incrementAndGet() == 1) {
                    bean.leavesATaskBehind(loop, () -> {
                        begun.countDown();
                        await(secondRound);
                    });
                    await(begun);
                } else {
                    secondRound.countDown();
                    bean.meetsWhatWasLeftBehind();
                }
            });
        } finally {
            secondRound.countDown();
        }
        List<String> rounds = rounds();
        assertEquals(2, rounds.size(), rounds.toString());
        assertTrue(rounds.get(1).endsWith("outside=1"), rounds.toString());
    }

    @Test
    void aTaskThatTheExecutorRunsOnTheWorkerIsPartOfItsTurn() throws Throwable {
        run(() -> new OutsideWorkBean().racesAnEventLoop(Runnable::run));
        assertOutside(0);
    }

    /** A thread the run has nothing to do with looks at a woven field all the while. */
    @Test
    void anotherThreadOfTheProgramCostsTheRoundNothing() throws Throwable {
        OutsideWorkBean other = new OutsideWorkBean();
        AtomicInteger looks = new AtomicInteger();
        AtomicBoolean over = new AtomicBoolean();
        Thread beside = new Thread(() -> {
            while (!over.get()) {
                looks.addAndGet(1 + other.looks());
            }
        }, "beside");
        beside.start();
        try {
            run(() -> {
                new OutsideWorkBean().handsOver(task -> { });
                int before = looks.get();
                while (looks.get() < before + 2) {
                    Thread.onSpinWait();
                }
            });
        } finally {
            over.set(true);
            beside.join();
        }
        assertOutside(0);
    }

    /** A thread and a queue of its own, as a network library has: nothing of it is woven. */
    private static final class EventLoop extends AbstractExecutorService {

        private final BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        private final Thread thread = new Thread(this::loop, "event-loop");
        private volatile boolean closed;

        EventLoop() {
            thread.setDaemon(true);
            thread.start();
        }

        private void loop() {
            try {
                while (!closed) {
                    tasks.take().run();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void execute(Runnable task) {
            tasks.add(task);
        }

        @Override
        public void shutdown() {
            closed = true;
            thread.interrupt();
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown();
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return closed;
        }

        @Override
        public boolean isTerminated() {
            return closed && !thread.isAlive();
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
            return thread.join(java.time.Duration.of(timeout, unit.toChronoUnit()));
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void aTimeoutThatNeverFiresCostsTheRoundNothing() throws Throwable {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            run(() -> new OutsideWorkBean().cancelsATimeout(scheduler));
        } finally {
            scheduler.shutdownNow();
        }
        assertOutside(0);
    }
}
