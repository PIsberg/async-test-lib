package se.deversity.asynctest.runner;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestListener;
import se.deversity.asynctest.AsyncTestListenerRegistry;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.telemetry.WovenCode;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code uninstrumentedRounds = N} adds rounds that run with the agent's code out of the classes, since that code can
 * hide the very race the test's own checks would catch (#2334). A stand-in plays the agent here;
 * {@code UninstrumentedRoundsWeavingTest} has the real one.
 */
class UninstrumentedRoundsTest {

    private static final int THREADS = 2;
    private static final int WATCHED = 3;

    /** What the stand-in agent was asked for, in order: "out" and "in". */
    private final List<String> asked = new CopyOnWriteArrayList<>();
    private final AtomicBoolean codeIsOut = new AtomicBoolean();

    @BeforeEach
    void anAgentIsAttached() {
        WovenCode.switchedBy(out -> {
            asked.add(out ? "out" : "in");
            codeIsOut.set(out);
            return 7;
        });
    }

    @AfterEach
    void noAgent() {
        WovenCode.switchedBy(null);
        System.clearProperty(SerialBodies.PROPERTY);
    }

    private static AsyncTestConfig.Builder config() {
        return AsyncTestConfig.builder().threads(THREADS).invocations(WATCHED).licenseMockMode(true);
    }

    private static Thread start(AsyncTestConfig config, AsyncTestRunner.Body body, AtomicReference<Throwable> thrown) {
        Thread runner = new Thread(() -> {
            try {
                AsyncTestRunner.run(config, body);
            } catch (Throwable failure) {
                thrown.set(failure);
            }
        });
        runner.start();
        return runner;
    }

    private record Outcome(String stderr, Throwable thrown) {
    }

    private static Outcome run(AsyncTestConfig config, AsyncTestRunner.Body body) {
        PrintStream real = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        Throwable thrown = null;
        try {
            AsyncTestRunner.run(config, body);
        } catch (Throwable failure) {
            thrown = failure;
        } finally {
            System.setErr(real);
        }
        return new Outcome(captured.toString(StandardCharsets.UTF_8), thrown);
    }

    @Test
    void theExtraRoundsRunWithTheCodeOutAndTheOthersWithItIn() throws Throwable {
        AtomicInteger with = new AtomicInteger();
        AtomicInteger without = new AtomicInteger();

        AsyncTestRunner.run(config().uninstrumentedRounds(5).build(),
                () -> (codeIsOut.get() ? without : with).incrementAndGet());

        assertEquals(THREADS * WATCHED, with.get());
        assertEquals(THREADS * 5, without.get());
        assertEquals(List.of("out", "in"), asked, "taken out once, and put back before the run is over");
    }

    @Test
    void aRunThatDidNotAskForThemLeavesTheCodeAlone() throws Throwable {
        AtomicInteger bodies = new AtomicInteger();

        AsyncTestRunner.run(config().build(), bodies::incrementAndGet);

        assertEquals(THREADS * WATCHED, bodies.get());
        assertEquals(List.of(), asked);
    }

    @Test
    void aRaceOnlyTheyCatchFailsTheTestAndTheOutputSaysWhichRoundsCaughtIt() {
        Outcome outcome = run(config().uninstrumentedRounds(5).includes(new DetectorType[] {DetectorType.BUSY_WAITING})
                .build(), () -> {
                    if (codeIsOut.get()) {
                        spin();
                        throw new IllegalStateException("claimed twice");
                    }
                });

        assertTrue(outcome.thrown() != null && outcome.thrown().toString().contains("claimed twice"),
                String.valueOf(outcome.thrown()));
        assertTrue(outcome.stderr().contains("failed in its 5 uninstrumented rounds, after its 3 other rounds passed"),
                outcome.stderr());
        assertFalse(outcome.stderr().contains("BusyWait"), "no detector has a say here: " + outcome.stderr());
        assertEquals(List.of("out", "in"), asked, "put back after a failure too");
    }

    @Test
    void aFailureBeforeThemEndsTheRun() {
        Outcome outcome = run(config().uninstrumentedRounds(5).build(), () -> {
            throw new IllegalStateException("fails with the code in");
        });

        assertTrue(outcome.thrown() != null, outcome.stderr());
        assertFalse(outcome.stderr().contains("uninstrumented rounds"), outcome.stderr());
        assertEquals(List.of(), asked);
    }

    @Test
    void aFindingThatFailsTheTestEndsTheRunToo() {
        Outcome outcome = run(config().uninstrumentedRounds(5).includes(new DetectorType[] {DetectorType.BUSY_WAITING})
                .failOn(FailOn.LOW).build(), UninstrumentedRoundsTest::spin);

        assertTrue(String.valueOf(outcome.thrown()).contains("failOn"), String.valueOf(outcome.thrown()));
        assertEquals(List.of(), asked);
    }

    @Test
    void theDetectorsCanBeRecordedToButGiveNoVerdict() {
        // Without the agent they miss the locks and hand-offs it would have shown them, so what they say is not to
        // be trusted; a body that calls one must still run.
        Outcome outcome = run(config().uninstrumentedRounds(5).includes(new DetectorType[] {DetectorType.BUSY_WAITING})
                .failOn(FailOn.LOW).build(), () -> {
                    if (codeIsOut.get()) {
                        spin();
                    }
                });

        assertEquals(null, outcome.thrown(), outcome.stderr());
        assertFalse(outcome.stderr().contains("BusyWait"), outcome.stderr());
    }

    private static void spin() {
        for (int i = 0; i < 20_000; i++) {
            AsyncTestContext.busyWaitDetector().recordLoopIteration();
        }
    }

    @Test
    void theyRunWithoutAnAgentToo() throws Throwable {
        WovenCode.switchedBy(null);
        AtomicInteger bodies = new AtomicInteger();

        AsyncTestRunner.run(config().uninstrumentedRounds(5).build(), bodies::incrementAndGet);

        assertEquals(THREADS * (WATCHED + 5), bodies.get(), "how often a body runs does not depend on the agent");
    }

    @Test
    void theirRoundsAreCountedOnFromTheOthers() throws Throwable {
        List<Integer> started = new CopyOnWriteArrayList<>();
        AsyncTestListener listener = new AsyncTestListener() {
            @Override
            public void onInvocationStarted(int round, int threads) {
                started.add(round);
            }
        };
        AsyncTestListenerRegistry.register(listener);
        try {
            AsyncTestRunner.run(config().uninstrumentedRounds(2).build(), () -> { });
        } finally {
            AsyncTestListenerRegistry.unregister(listener);
        }

        assertEquals(List.of(0, 1, 2, 3, 4), started);
    }

    @Test
    void theOperatingSystemSchedulesThemWhenAControlledScheduleRanTheOthers() throws Throwable {
        List<String> events = eventsOf(ConcurrencyRunner.class, () -> AsyncTestRunner.run(
                config().controlledSchedule(true).uninstrumentedRounds(4).build(),
                () -> assertNotEquals(0L, AsyncTestContext.replaySeed(), "the seed is there to read in either")));

        assertEquals(WATCHED, events.stream().filter(event -> event.contains("runner.schedule.round")).count(),
                "one for each round the schedule decided: " + events);
        assertEquals(WATCHED + 4, events.stream().filter(event -> event.contains("runner.round.done")).count());
    }

    @Test
    void theyWaitForARunInAnotherThreadAndItsDetectorsNeverMissTheCode() throws Exception {
        CountDownLatch otherIsInside = new CountDownLatch(THREADS);
        CountDownLatch otherMayEnd = new CountDownLatch(1);
        AtomicBoolean outUnderTheOther = new AtomicBoolean();
        Thread other = start(config().invocations(1).timeoutMs(30_000).build(), () -> {
            otherIsInside.countDown();
            otherMayEnd.await();
            if (codeIsOut.get()) {
                outUnderTheOther.set(true);
            }
        }, new AtomicReference<>());
        assertTrue(otherIsInside.await(20, TimeUnit.SECONDS));

        AtomicReference<Throwable> thrown = new AtomicReference<>();
        CountDownLatch watchedRoundsDone = new CountDownLatch(THREADS * WATCHED);
        Thread asking = start(config().timeoutMs(30_000).uninstrumentedRounds(1).build(), watchedRoundsDone::countDown,
                thrown);
        assertTrue(watchedRoundsDone.await(20, TimeUnit.SECONDS), "two runs that need the code overlap");
        asking.join(300);
        assertTrue(asking.isAlive(), "it waits for the other run");
        assertEquals(List.of(), asked);

        otherMayEnd.countDown();
        other.join(20_000);
        asking.join(20_000);
        assertFalse(outUnderTheOther.get());
        assertEquals(List.of("out", "in"), asked);
        assertEquals(null, thrown.get());
    }

    @Test
    void theyAreLeftOutWhenTheOtherRunDoesNotEnd() throws Throwable {
        CountDownLatch otherIsInside = new CountDownLatch(THREADS);
        CountDownLatch otherMayEnd = new CountDownLatch(1);
        Thread other = start(config().invocations(1).timeoutMs(60_000).build(), () -> {
            otherIsInside.countDown();
            otherMayEnd.await();
        }, new AtomicReference<>());
        assertTrue(otherIsInside.await(20, TimeUnit.SECONDS));
        AtomicInteger bodies = new AtomicInteger();
        try {
            List<String> events = eventsOf(UninstrumentedRounds.class, () -> AsyncTestRunner.run(
                    config().timeoutMs(1_000).uninstrumentedRounds(5).build(), bodies::incrementAndGet));

            assertEquals(1, events.size(), events.toString());
            assertTrue(events.get(0).startsWith("WARN runner.uninstrumented.skipped test=")
                    && events.get(0).contains("rounds=5 reason=\"other runs were still in progress after "), events.get(0));
            assertEquals(THREADS * WATCHED, bodies.get());
            assertEquals(List.of(), asked);
        } finally {
            otherMayEnd.countDown();
            other.join(20_000);
        }
    }

    @Test
    void aRunStartedByAnotherOnItsOwnThreadDoesNotWaitForIt() throws Throwable {
        AtomicInteger inner = new AtomicInteger();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        AtomicBoolean started = new AtomicBoolean();
        AsyncTestListener listener = new AsyncTestListener() {
            @Override
            public void onInvocationStarted(int round, int threads) {
                if (started.compareAndSet(false, true)) {
                    try {
                        AsyncTestRunner.run(config().uninstrumentedRounds(5).build(), inner::incrementAndGet);
                    } catch (Throwable failure) {
                        failed.set(failure);
                    }
                }
            }
        };
        AsyncTestListenerRegistry.register(listener);
        try {
            AsyncTestRunner.run(config().build(), () -> { });
        } finally {
            AsyncTestListenerRegistry.unregister(listener);
        }

        assertEquals(null, failed.get());
        assertEquals(THREADS * WATCHED, inner.get(), "the run around it needs the code");
        assertEquals(List.of(), asked);
    }

    @Test
    void theControlRunOfOneBodyAtATimeHasNone() throws Throwable {
        System.setProperty(SerialBodies.PROPERTY, "true");
        AtomicInteger bodies = new AtomicInteger();

        AsyncTestRunner.run(config().uninstrumentedRounds(5).build(), bodies::incrementAndGet);

        assertEquals(THREADS * WATCHED, bodies.get());
        assertEquals(List.of(), asked);
    }

    @Test
    void aTimeoutInThemIsReportedAsOneAndSaysNoDetectorWatched() {
        CountDownLatch never = new CountDownLatch(1);
        Outcome outcome = run(config().timeoutMs(1_500).uninstrumentedRounds(1).build(), () -> {
            if (codeIsOut.get()) {
                never.await();
            }
        });

        assertTrue(String.valueOf(outcome.thrown()).contains("timed out"), String.valueOf(outcome.thrown()));
        assertTrue(outcome.stderr().contains("No detector watched"), outcome.stderr());
        assertEquals(List.of("out", "in"), asked);
    }

    @Test
    void anAgentThatCannotTakeItsCodeOutGetsNone() {
        assertTrue(UninstrumentedRounds.codeStaysIn(true, false), "they would run the code they are to run without");
        assertFalse(UninstrumentedRounds.codeStaysIn(true, true));
        assertFalse(UninstrumentedRounds.codeStaysIn(false, false), "no agent, no code");
    }

    /** The two events are a contract, like the runner's own: they are what says that these rounds ran, or did not. */
    @Test
    void theLogSaysThatTheyRan() throws Throwable {
        List<String> events = eventsOf(UninstrumentedRounds.class,
                () -> AsyncTestRunner.run("claims", config().uninstrumentedRounds(5).build(), () -> { }));

        assertEquals(1, events.size(), events.toString());
        assertTrue(events.get(0).matches("DEBUG runner\\.uninstrumented\\.start test=\\S+ rounds=5 classes=7 takeOutMs=\\d+"),
                events.get(0));
    }

    private interface Run {
        void run() throws Throwable;
    }

    private static List<String> eventsOf(Class<?> source, Run run) throws Throwable {
        Logger logger = (Logger) LoggerFactory.getLogger(source);
        Level previous = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.setLevel(Level.DEBUG);
        logger.addAppender(appender);
        try {
            run.run();
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previous);
        }
        return appender.list.stream().map(event -> event.getLevel() + " " + event.getFormattedMessage()).toList();
    }

    @Test
    void aNegativeNumberIsRefused() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> config().uninstrumentedRounds(-1).build());
        assertTrue(refused.getMessage().contains("uninstrumentedRounds"), refused.getMessage());
    }
}
