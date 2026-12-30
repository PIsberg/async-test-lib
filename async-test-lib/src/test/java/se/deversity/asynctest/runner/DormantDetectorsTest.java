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
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.Preset;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A detector that a test names and that nothing could feed says so (#2335). */
class DormantDetectorsTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(DormantDetectors.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private Level before;

    @BeforeEach
    void listen() {
        DormantDetectors.ANNOUNCED.clear();
        before = logger.getLevel();
        logger.setLevel(Level.INFO);
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void stopListening() {
        logger.detachAppender(appender);
        logger.setLevel(before);
    }

    private List<String> said() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    private static AsyncTestConfig.Builder small() {
        return AsyncTestConfig.builder().threads(2).invocations(1);
    }

    private static AsyncTestConfig namingTheTimers() {
        return small().includes(new DetectorType[] {DetectorType.TIMER}).build();
    }

    @Test
    void oneThatOnlyHearsWhatIsRecordedSaysSoOnce() throws Throwable {
        AsyncTestRunner.run(namingTheTimers(), () -> { });
        AsyncTestRunner.run(namingTheTimers(), () -> { });

        assertEquals(1, said().size(), said()::toString);
        String event = said().get(0);
        assertTrue(event.startsWith("runner.detector.dormant test=run detector=TimerDetector type=TIMER "), event);
        assertTrue(event.contains("AsyncTestContext.detector(TimerDetector.class)"), "it names what to call: " + event);
        assertEquals(Level.INFO, appender.list.get(0).getLevel());
    }

    @Test
    void oneThatWasAskedForIsNotDormant() throws Throwable {
        AsyncTestRunner.run(namingTheTimers(), AsyncTestContext::timerDetector);

        assertEquals(List.of(), said());
    }

    @Test
    void aBundleNamesNobody() throws Throwable {
        AsyncTestRunner.run(small().preset(Preset.ESSENTIALS).build(), () -> { });
        AsyncTestRunner.run(small().detectAll(true).build(), () -> { });

        assertEquals(List.of(), said());
    }

    @Test
    void oneTheAgentFeedsMissesTheAgent() {
        Set<DetectorType> fedByTheAgent = EnumSet.of(DetectorType.SHARED_COLLECTIONS);

        DormantDetectors.announce(fedByTheAgent, "body", true);
        assertEquals(List.of(), said(), "with the agent there it may well have looked");

        DormantDetectors.announce(fedByTheAgent, "body", false);
        assertEquals(1, said().size(), said()::toString);
        assertTrue(said().get(0).contains("-javaagent:"), said()::toString);
    }

    @Test
    void theOnesThatFeedThemselvesOrHaveALineOfTheirOwnAreLeftOut() {
        DormantDetectors.announce(EnumSet.of(DetectorType.DEADLOCKS, DetectorType.LIVELOCKS,
                DetectorType.ATOMICITY_VIOLATIONS, DetectorType.DAEMON_THREAD_HYGIENE), "body", false);

        assertEquals(List.of(), said());
    }
}
