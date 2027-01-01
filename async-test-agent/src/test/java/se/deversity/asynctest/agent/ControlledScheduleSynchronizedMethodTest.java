package se.deversity.asynctest.agent;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.agentfixture.SynchronizedMethodLedger;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.lang.reflect.Modifier;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * With {@code synchronizedMethods=true} the seed, and not the JVM, decides who enters a {@code synchronized} method
 * (#2113).
 *
 * <p>The monitor of such a method comes from its access flag, before any woven call, so a schedule cannot stop a worker
 * ahead of it. Two cases then escaped: several workers blocked on one monitor, and one that enters it again before the
 * one it was handed to wakes. Four workers that each enter three times in a row meet both.
 *
 * <p>Its own class because {@code selfAttach} is once per JVM and {@code forkEvery=1} gives each test class its own.
 */
@Tag("e2e")
class ControlledScheduleSynchronizedMethodTest {

    private static final int THREADS = 4;
    private static final int ENTRIES = 3;
    private static final int SEEDS = 20;

    private Logger runnerLog;
    private ListAppender<ILoggingEvent> appender;
    private Level previousLevel;

    @BeforeAll
    static void attach() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach(
                "includes=com.example.agentfixture,fields=true,collections=true,synchronizedMethods=true");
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

    /**
     * The rounds, in a class of their own: whoever lists this test's methods, as JUnit does to find the tests, loads every
     * type they name, lambda bodies included, and a ledger loaded before the agent came would keep its flags.
     */
    private static final class Rounds {

        private interface Body {
            void run(SynchronizedMethodLedger ledger, int worker);
        }

        private static SynchronizedMethodLedger round(long seed, Body body) throws Throwable {
            SynchronizedMethodLedger ledger = new SynchronizedMethodLedger();
            AtomicInteger workers = new AtomicInteger();
            AsyncTestRunner.run(AsyncTestConfig.builder().threads(THREADS).invocations(1)
                    .replaySeed(seed).controlledSchedule(true).timeoutMs(60_000)
                    .licenseMockMode(true).build(), () -> {
                        int worker = workers.getAndIncrement();
                        for (int entry = 0; entry < ENTRIES; entry++) {
                            body.run(ledger, worker);
                        }
                    });
            return ledger;
        }

        static List<Integer> orderOfEntries(long seed) throws Throwable {
            return round(seed, SynchronizedMethodLedger::enter).order();
        }

        static int entriesThatFail(long seed) throws Throwable {
            return round(seed, (ledger, worker) ->
                    assertThrows(IllegalStateException.class, () -> ledger.enterAndFail(worker))).entries();
        }

        static int sharedEntries(long seed) throws Throwable {
            round(seed, (ledger, worker) -> SynchronizedMethodLedger.enterShared());
            return SynchronizedMethodLedger.takeShared();
        }

        static boolean flagged() throws NoSuchMethodException {
            return Modifier.isSynchronized(SynchronizedMethodLedger.class.getMethod("enter", int.class).getModifiers());
        }
    }

    private void assertNoRoundEscaped(int expected) {
        List<String> rounds = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.startsWith("runner.schedule.round")).toList();
        assertEquals(expected, rounds.size(), rounds.toString());
        assertTrue(rounds.stream().allMatch(m -> m.contains("escapes=0")),
                "the JVM decided who entered a synchronized method: " + rounds);
        assertTrue(rounds.stream().anyMatch(m -> !m.contains("switches=0")),
                "no round changed hands, so nothing was exercised: " + rounds);
    }

    @Test
    @DisplayName("workers that enter a synchronized method back to back enter in the order the seed gives, every time")
    void backToBackEntriesReplay() throws Throwable {
        for (long seed = 1; seed <= SEEDS; seed++) {
            List<Integer> once = Rounds.orderOfEntries(seed);
            List<Integer> again = Rounds.orderOfEntries(seed);
            assertEquals(THREADS * ENTRIES, once.size(), "seed " + seed + ": the monitor guards the ledger");
            assertEquals(once, again, "seed " + seed + " entered in another order the second time");
        }
        assertNoRoundEscaped(2 * SEEDS);
    }

    @Test
    @DisplayName("a monitor left by an exception goes to the worker the seed picks, not to the one the JVM wakes")
    void anExceptionOutOfTheMethodReplays() throws Throwable {
        for (long seed = 1; seed <= SEEDS; seed++) {
            assertEquals(THREADS * ENTRIES, Rounds.entriesThatFail(seed), "seed " + seed);
        }
        assertNoRoundEscaped(SEEDS);
    }

    @Test
    @DisplayName("the monitor of a class, which a static synchronized method takes, is the schedule's to give too")
    void aStaticMethodReplays() throws Throwable {
        for (long seed = 1; seed <= SEEDS; seed++) {
            assertEquals(THREADS * ENTRIES, Rounds.sharedEntries(seed), "seed " + seed);
        }
        assertNoRoundEscaped(SEEDS);
    }

    @Test
    @DisplayName("what the option costs: reflection no longer calls the method synchronized")
    void theFlagIsGone() throws Exception {
        assertFalse(Rounds.flagged());
    }
}
