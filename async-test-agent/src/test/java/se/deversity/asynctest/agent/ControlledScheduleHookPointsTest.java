package se.deversity.asynctest.agent;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.agentfixture.HookOnlyRaces;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A substituted collection or atomic call is a scheduling point of a controlled schedule (#1023).
 *
 * <p>{@link ControlledScheduleWeavingTest} covers woven field accesses. Here the fixture has none:
 * {@link HookOnlyRaces} takes its map and its atomic as parameters, so a {@code containsKey} then
 * {@code put} on a shared {@code HashMap}, and a {@code get} then {@code set} on an
 * {@code AtomicInteger}, contain no woven instruction but the substituted calls. Before those hooks
 * were points, the whole body ran in one turn and no seed could lose either update; a check-then-act
 * in unmodified code was the one race the schedule could not force.
 *
 * <p>Its own class because {@code selfAttach} is once per JVM and {@code forkEvery=1} gives each
 * test class its own.
 */
@Tag("e2e")
class ControlledScheduleHookPointsTest {

    private Logger runnerLog;
    private ListAppender<ILoggingEvent> appender;
    private Level previousLevel;

    @BeforeAll
    static void attachWithCollectionAndFieldWeaving() {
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

    private List<String> rounds() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.startsWith("runner.schedule.round")).toList();
    }

    /** Whether the last round ran with no escape, the only kind a seed promises to replay. */
    private boolean lastRoundExact() {
        List<String> rounds = rounds();
        return !rounds.isEmpty() && rounds.get(rounds.size() - 1).contains("escapes=0");
    }

    private static AsyncTestConfig controlled(long seed) {
        return AsyncTestConfig.builder().threads(2).invocations(1).replaySeed(seed)
                .controlledSchedule(true).timeoutMs(60_000).licenseMockMode(true).build();
    }

    /** Two workers claim one key in a fresh map; returns how many believed they put it. */
    private int winners(long seed) throws Throwable {
        Map<String, Integer> map = new HashMap<>();
        AtomicInteger winners = new AtomicInteger();
        AsyncTestRunner.run(controlled(seed), () -> {
            if (HookOnlyRaces.claim(map, "key", 1)) {
                winners.incrementAndGet();
            }
        });
        return winners.get();
    }

    /** Two workers bump one fresh atomic once each; returns the final count. */
    private int finalCount(long seed) throws Throwable {
        AtomicInteger count = new AtomicInteger();
        AsyncTestRunner.run(controlled(seed), () -> HookOnlyRaces.bump(count));
        return count.get();
    }

    @Test
    void aCheckThenPutOnAPlainMapIsSplitBySomeSeed_andThatSeedReplays() throws Throwable {
        assertRaceFoundAndReplayed(this::winners, 2, 1,
                "containsKey then put on a shared HashMap");
    }

    @Test
    void aGetThenSetOnAnAtomicIsSplitBySomeSeed_andThatSeedReplays() throws Throwable {
        assertRaceFoundAndReplayed(this::finalCount, 1, 2,
                "get then set on a shared AtomicInteger");
    }

    private interface Round {
        int outcome(long seed) throws Throwable;
    }

    /**
     * Finds a seed that loses the race and one that keeps it, then replays each ten times.
     *
     * <p>Exact replay is promised only for a round no worker escaped: an escape, a worker the watcher
     * saw blocked or stalled, is counted because it voids the promise. On #1651's Gradle (21) run a
     * replay of seed 1 here lost the update the seed had kept (#1652), and this test, unlike
     * {@code ControlledScheduleWeavingTest} (#1063), compared every replay. So seeds are chosen,
     * and replays compared, only from escape-free rounds; a divergence with no escape still fails,
     * with the round lines in the message.
     */
    private void assertRaceFoundAndReplayed(Round round, int lost, int kept, String shape)
            throws Throwable {
        long losing = 0L;
        long keeping = 0L;
        for (long seed = 1; seed <= 64 && (losing == 0L || keeping == 0L); seed++) {
            int outcome = round.outcome(seed);
            if (!lastRoundExact()) {
                continue;
            }
            if (outcome == lost && losing == 0L) {
                losing = seed;
            } else if (outcome == kept && keeping == 0L) {
                keeping = seed;
            }
        }
        assertTrue(losing != 0L, "no seed in 1..64 switched workers inside " + shape
                + ", so the substituted calls are not scheduling points");
        assertTrue(keeping != 0L, "every seed in 1..64 lost the race in " + shape);
        int compared = 0;
        for (int run = 0; run < 10; run++) {
            int replayedLoss = round.outcome(losing);
            if (lastRoundExact()) {
                assertEquals(lost, replayedLoss, "seed " + losing + " must lose the race on every replay,"
                        + " and the round did not escape: " + rounds());
                compared++;
            }
            int replayedKeep = round.outcome(keeping);
            if (lastRoundExact()) {
                assertEquals(kept, replayedKeep, "seed " + keeping + " must keep it on every replay,"
                        + " and the round did not escape: " + rounds());
                compared++;
            }
        }
        assertTrue(compared >= 16, "too few escape-free replays to test replay (" + compared + " of 20): "
                + rounds());
    }
}
