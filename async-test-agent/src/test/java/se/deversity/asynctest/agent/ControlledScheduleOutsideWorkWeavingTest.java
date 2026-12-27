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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ScheduledExecutorService;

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
        AsyncTestRunner.run(AsyncTestConfig.builder().threads(1).invocations(1).replaySeed(7L)
                .controlledSchedule(true).timeoutMs(60_000).licenseMockMode(true).build(), body);
    }

    private void assertOutside(int expected) {
        List<String> rounds = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.startsWith("runner.schedule.round")).toList();
        assertEquals(1, rounds.size(), rounds.toString());
        assertTrue(rounds.get(0).contains("escapes=0 ") && rounds.get(0).endsWith("outside=" + expected),
                "expected escapes=0 and outside=" + expected + ": " + rounds);
    }

    @Test
    void aSeedIsNotOfferedForReplayWhenTheWorkerRacedAScheduledTask() {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        PrintStream err = System.err;
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        System.setErr(new PrintStream(said, true, StandardCharsets.UTF_8));
        try {
            assertThrows(AssertionError.class, () -> run(() -> new OutsideWorkBean().readsWhatAScheduledTaskWrote(scheduler)));
        } finally {
            System.setErr(err);
            scheduler.shutdownNow();
        }
        assertOutside(1);
        String printed = said.toString(StandardCharsets.UTF_8);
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
