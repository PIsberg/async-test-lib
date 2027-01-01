package se.deversity.asynctest.runner;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.E2E;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import se.deversity.asynctest.AgentPoolHooks;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.ConditionVariableDetector;
import se.deversity.asynctest.diagnostics.DeadlockDetector;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.List;
import java.util.concurrent.Exchanger;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

import org.junit.platform.testkit.engine.EngineTestKit;

/**
 * The runner's DEBUG events are a contract.
 *
 * <p>Every timing decision in a run is derived from values resolved once inside
 * {@code execute()}: the timeout multiplier, the effective timeout, and the thread count, which
 * stress mode can override so it is not the number on the annotation. None of that is
 * observable from a test's pass or fail, which is exactly why {@code runner.config} exists and
 * why it is asserted here: it is the line that explains a run that behaved differently on CI.
 *
 * <p>Renaming an event or a field asserted here is a breaking change. See CLAUDE.md, "Logging".
 */
@DisplayName("ConcurrencyRunner DEBUG events")
@E2E
class ConcurrencyRunnerLogContractTest {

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

    private List<String> events() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    private String eventStartingWith(String prefix) {
        return events().stream()
            .filter(m -> m.startsWith(prefix))
            .findFirst()
            .orElseThrow(() -> new AssertionError(
                "no '" + prefix + "' event was logged; got " + events()));
    }

    @Test
    @DisplayName("one run emits the resolved configuration and one event per round")
    void theRunNarratesItsOwnConfiguration() {
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(NarratedDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        String config = eventStartingWith("runner.config");
        assertTrue(config.contains("test=narrated"), "the event names the test: " + config);
        assertTrue(config.contains("threads=3"), "the thread count actually used: " + config);
        assertTrue(config.contains("invocations=2"), "the invocation count: " + config);
        assertTrue(config.contains("effectiveTimeoutMs="),
            "the effective budget every downstream timeout derives from: " + config);
        assertTrue(config.contains("multiplier="),
            "the multiplier that explains a CI-only difference: " + config);
        assertTrue(config.contains("detectors=" + se.deversity.asynctest.DetectorType.values().length
                + " selection=all"), "how many detectors ran, and which selection: " + config);
        assertTrue(config.contains("replaySeed=0 ") && config.matches(".* runSeed=-?[1-9]\\d* .*"),
            "the seed the rounds' seeds were drawn from, for a check that fails after the run: " + config);
        assertTrue(config.contains("schedule=os"), "who decides the interleaving: " + config);
        assertTrue(config.contains("interrupts=off"), "no interrupt is injected unless asked: " + config);
        assertTrue(events().stream().noneMatch(m -> m.startsWith("runner.interrupt ")),
            "a run that injects nothing narrates no injection: " + events());

        assertEquals(2, events().stream().filter(m -> m.startsWith("runner.round.start")).count(),
            "one start event per invocation: " + events());
        assertEquals(2, events().stream().filter(m -> m.startsWith("runner.round.done")).count(),
            "one done event per invocation: " + events());
        assertTrue(eventStartingWith("runner.round.start").contains("seed="),
            "every round carries the replay seed, which is the reproduction handle");
        assertTrue(eventStartingWith("runner.round.done").contains("durationMs="),
            "the round reports what it cost");
    }

    @Test
    @DisplayName("every event of a named programmatic run carries that name (#2349)")
    void aNamedProgrammaticRunIsCalledByItsName() throws Throwable {
        AsyncTestConfig config = AsyncTestConfig.builder().threads(2).invocations(2).controlledSchedule(true)
            .uninstrumentedRounds(1).build();

        AsyncTestRunner.run("checkoutRace", config, () -> { });
        List<String> named = events();
        AsyncTestRunner.run(config, () -> { });
        List<String> unnamed = events().subList(named.size(), events().size());

        for (String event : List.of("runner.config", "runner.round.start", "runner.round.done", "runner.schedule.round")) {
            assertTrue(named.stream().anyMatch(m -> m.startsWith(event + " test=checkoutRace ")), event + ": " + named);
            assertTrue(unnamed.stream().anyMatch(m -> m.startsWith(event + " test=run ")), event + ": " + unnamed);
        }
        assertEquals(List.of(), named.stream().filter(m -> m.contains(" test=run ")).toList(),
            "no event of a named run falls back to the name of the method the engine invoked");
    }

    @Test
    @DisplayName("a perturbed run says so in its config event (#2042)")
    void aPerturbedRunSaysSo() {
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(PerturbedDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        String config = eventStartingWith("runner.config");
        assertTrue(config.contains("schedule=perturbed"), "the annotation reached the runner: " + config);
    }

    @Test
    @DisplayName("a controlled schedule says so, runs on platform workers and narrates every round")
    void aControlledScheduleNarratesItself() {
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(ControlledDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        String config = eventStartingWith("runner.config");
        assertTrue(config.contains("schedule=controlled scheduleDepth=3 "), "the annotation reached the runner: " + config);
        assertTrue(config.contains("virtualThreads=false"),
            "a controlled round runs on platform workers whatever useVirtualThreads says, and the"
                + " config event reports what was used: " + config);
        List<String> rounds = events().stream().filter(m -> m.startsWith("runner.schedule.round")).toList();
        assertEquals(2, rounds.size(), "one schedule event per round: " + events());
        assertTrue(rounds.get(0).contains("seed=11 ") && rounds.get(0).contains("steps=2 "),
            "the round's seed and the points its two workers reached: " + rounds.get(0));
    }

    @Test
    @DisplayName("the replay line says what the seed replays")
    void theReplayLineSaysWhatTheSeedReplays() {
        String plain = RunReporter.replayHint(5L, 8, null, 3);
        assertTrue(plain.contains("replaySeed=5L") && plain.contains("@AsyncTest(threads = 8, replaySeed = 5L) repeats the seed's random choices"),
            plain);
        // The machine interleaved that round, so no seed brings it back, with a controlled schedule or without (#2338).
        assertTrue(plain.contains("not how the threads interleaved") && plain.contains("controlledSchedule = true"), plain);
        String exact = RunReporter.replayHint(5L, 8,
            new se.deversity.asynctest.telemetry.ControlledSchedule.Summary(5L, 8, 3, 0), 3);
        // corpus-eval's UsefulnessComparison.SeedLine reads these two phrases to measure whether a
        // printed seed replays (#1943); reworded, it reads no seed and the measurement goes blank.
        assertTrue(exact.startsWith("[AsyncTest] Failure with replaySeed=5L ")
            && exact.endsWith(" @AsyncTest(threads = 8, replaySeed = 5L, controlledSchedule = true) replays this interleaving."), exact);
        String deep = RunReporter.replayHint(-5L, 2,
            new se.deversity.asynctest.telemetry.ControlledSchedule.Summary(-5L, 8, 3, 0), 6);
        assertTrue(deep.contains("@AsyncTest(threads = 2, replaySeed = -5L, scheduleDepth = 6, controlledSchedule = true) replays"), deep);
        String escaped = RunReporter.replayHint(5L, 8,
            new se.deversity.asynctest.telemetry.ControlledSchedule.Summary(5L, 8, 3, 2), 3);
        assertTrue(escaped.startsWith("[AsyncTest] Failure with replaySeed=5L ")
            && escaped.contains("@AsyncTest(threads = 8, replaySeed = 5L, controlledSchedule = true) runs the round again, but 2 time(s) a worker")
            && escaped.contains("may interleave differently"), escaped);
        // Nor does a seed bring back work that ran on a thread the schedule does not control (#2297).
        String raced = RunReporter.replayHint(5L, 8,
            new se.deversity.asynctest.telemetry.ControlledSchedule.Summary(5L, 8, 3, 0, 0, 1), 3);
        assertTrue(raced.startsWith("[AsyncTest] Failure with replaySeed=5L ")
            && raced.contains("runs the round again, but 1 time(s) work started")
            && raced.contains("may interleave differently") && !raced.contains("a worker stopped"), raced);
        String both = RunReporter.replayHint(5L, 8,
            new se.deversity.asynctest.telemetry.ControlledSchedule.Summary(5L, 8, 3, 2, 0, 1), 3);
        assertTrue(both.contains("but 2 time(s) a worker stopped")
            && both.contains("left the schedule, and 1 time(s) work started"), both);
        // What an agent option puts an end to is said with the option's name (#2113).
        String chosen = RunReporter.replayHint(5L, 8,
            new se.deversity.asynctest.telemetry.ControlledSchedule.Summary(5L, 8, 3, 4, 0, 1, 3, null), 3);
        assertTrue(chosen.contains("but 4 time(s) a worker stopped")
            && chosen.contains("(3 of them where the JVM chose who enters a synchronized method")
            && chosen.contains("synchronizedMethods=true") && chosen.contains("and 1 time(s) work started"), chosen);
        assertFalse(both.contains("synchronizedMethods"), both);
        // A thread nobody can place does not take the promise back, and the line names it (#2321).
        String beside = RunReporter.replayHint(5L, 8,
            new se.deversity.asynctest.telemetry.ControlledSchedule.Summary(5L, 8, 3, 0, 0, 0, 0, "event-loop"), 3);
        assertTrue(beside.contains("replays this interleaving. The thread \"event-loop\" was in woven code meanwhile")
            && beside.endsWith("if the body gave it work, a replay may interleave differently."), beside);
    }

    @Test
    @DisplayName("the run seed lines promise a replay only where nothing left the schedule (#2108, #2106)")
    void theRunSeedLinesSayWhatTheSeedRepeats() {
        RunReporter.Unscheduled none = RunReporter.Unscheduled.NONE;
        String plain = RunReporter.failedRunSeedHint(5L, 3, 8, false, 3, none);
        assertTrue(plain.startsWith("[AsyncTest] 3 round(s) of 8 thread(s) completed before the failure")
            && plain.contains("runSeed=5L.") && plain.contains("@AsyncTest(threads = 8, runSeed = 5L) repeats the random choices")
            && !plain.contains("controlledSchedule") && !plain.contains("Over the run"), plain);
        String exact = RunReporter.failedRunSeedHint(5L, 3, 8, true, 3, none);
        assertTrue(exact.contains("@AsyncTest(threads = 8, runSeed = 5L, controlledSchedule = true) replays the run from its first round.")
            && !exact.contains("Over the run"), exact);
        String escaped = RunReporter.failedRunSeedHint(5L, 3, 8, true, 3, new RunReporter.Unscheduled(4, 0));
        assertTrue(escaped.contains("Over the run, 4 time(s) a worker")
            && escaped.contains("may interleave differently"), escaped);
        String completed = RunReporter.completedRunSeedHint(5L, 8, 3, none);
        assertTrue(completed.startsWith("[AsyncTest] Every round of 8 thread(s) completed under controlledSchedule")
            && completed.contains("runSeed=5L.") && !completed.contains("Over the run")
            && completed.endsWith("@AsyncTest(threads = 8, runSeed = 5L, controlledSchedule = true) replays the run."), completed);
        assertTrue(RunReporter.completedRunSeedHint(5L, 8, 3, new RunReporter.Unscheduled(2, 0))
            .contains("Over the run, 2 time(s) a worker"));
        String raced = RunReporter.completedRunSeedHint(5L, 8, 3, new RunReporter.Unscheduled(0, 3));
        assertTrue(raced.contains("Over the run, 3 time(s) work started")
            && raced.contains("may interleave differently"), raced);
        for (String deep : List.of(RunReporter.failedRunSeedHint(5L, 3, 8, true, 6, none),
                RunReporter.completedRunSeedHint(5L, 8, 6, none), RunReporter.timedOutRunSeedHint(5L, 0, 8, true, 6, none))) {
            assertTrue(deep.contains("@AsyncTest(threads = 8, runSeed = 5L, scheduleDepth = 6, controlledSchedule = true) replays the run"), deep);
        }
        String beside = RunReporter.completedRunSeedHint(5L, 8, 3, none
            .plus(new se.deversity.asynctest.telemetry.ControlledSchedule.Summary(5L, 8, 3, 0, 0, 0, 0, "event-loop"))
            .plus(new se.deversity.asynctest.telemetry.ControlledSchedule.Summary(6L, 8, 3, 0, 0, 0, 0, "another")));
        assertTrue(beside.contains("replays the run. The thread \"event-loop\" was in woven code meanwhile"), beside);
        String timedOut = RunReporter.timedOutRunSeedHint(5L, 0, 8, true, 3, none);
        assertTrue(timedOut.startsWith("[AsyncTest] The run timed out after 0 completed round(s) of 8 thread(s)")
            && timedOut.contains("runSeed=5L.") && timedOut.contains("from its first round."), timedOut);
    }

    @Test
    @DisplayName("a bare annotation's run says it ran the ESSENTIALS preset (#956)")
    void theRunSaysWhichDetectorsRan() {
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(BareDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        String config = eventStartingWith("runner.config");
        assertTrue(config.contains("detectors=" + se.deversity.asynctest.Preset.ESSENTIALS.enabled().size()
                + " selection=ESSENTIALS"),
            "1.13.0 runs 12 detectors where 1.12 ran 146 for the same annotation; the run must"
                + " say so: " + config);
    }

    @Test
    @DisplayName("the first run that skips detectors says so once, at INFO (#956)")
    void aPartialSelectionIsAnnouncedOnceAtInfo() {
        ConcurrencyRunner.PARTIAL_SELECTION_LOGGED.set(false);

        // Every detector: nothing was left out, so nothing to announce.
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(NarratedDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));
        for (int i = 0; i < 2; i++) {
            EngineTestKit.engine("junit-jupiter")
                .selectors(selectClass(BareDummy.class))
                .execute()
                .testEvents()
                .assertStatistics(stats -> stats.succeeded(1));
        }

        List<ILoggingEvent> announcements = appender.list.stream()
            .filter(e -> e.getFormattedMessage().startsWith("runner.selection.partial"))
            .toList();
        assertEquals(1, announcements.size(),
            "once per JVM, and only for a run that left detectors out: a suite of bare"
                + " annotations must not repeat it per test. Got: " + events());
        assertSame(Level.INFO, announcements.get(0).getLevel(),
            "INFO, not DEBUG: since 1.13.0 a passing bare @AsyncTest runs 12 detectors where 1.12"
                + " ran 146, and the user it affects does not have DEBUG on");
        String message = announcements.get(0).getFormattedMessage();
        assertTrue(message.contains("test=bare"), "names the test that triggered it: " + message);
        assertTrue(message.contains("detectors=" + se.deversity.asynctest.Preset.ESSENTIALS.enabled().size()
                + " of=" + se.deversity.asynctest.DetectorType.values().length
                + " selection=ESSENTIALS"), "how many ran, of how many, and which selection: " + message);
        assertTrue(message.contains("-Dasync-test.detectAll=true"),
            "the hint names the run-wide switch that turns every detector on: " + message);
    }

    @Test
    @DisplayName("the selection label names a preset only for its exact set")
    void theSelectionLabelNamesWhatRan() {
        assertEquals("CI_FAST", ConcurrencyRunner.selectionLabel(
                java.util.EnumSet.copyOf(se.deversity.asynctest.Preset.CI_FAST.enabled())));
        assertEquals("NONE", ConcurrencyRunner.selectionLabel(
                java.util.EnumSet.noneOf(se.deversity.asynctest.DetectorType.class)));
        assertEquals("custom", ConcurrencyRunner.selectionLabel(
                java.util.EnumSet.of(se.deversity.asynctest.DetectorType.DEADLOCKS)));
        java.util.Set<se.deversity.asynctest.DetectorType> essentialsPlusOne =
                java.util.EnumSet.copyOf(se.deversity.asynctest.Preset.ESSENTIALS.enabled());
        essentialsPlusOne.add(se.deversity.asynctest.DetectorType.FALSE_SHARING);
        assertEquals("custom", ConcurrencyRunner.selectionLabel(essentialsPlusOne));
    }

    @Test
    @DisplayName("the first run without the agent announces it once, at INFO")
    void agentAbsenceIsAnnouncedOnceAtInfo() {
        ConcurrencyRunner.AGENT_ABSENCE_LOGGED.set(false);

        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(NarratedDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(NarratedDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        List<ILoggingEvent> announcements = appender.list.stream()
            .filter(e -> e.getFormattedMessage().startsWith("runner.agent.absent"))
            .toList();
        assertEquals(1, announcements.size(),
            "the agent's absence is a JVM-global fact: exactly one announcement across "
                + "any number of runs, or a large suite drowns in repetition. Got: " + events());
        ILoggingEvent announcement = announcements.get(0);
        assertSame(Level.INFO, announcement.getLevel(),
            "INFO, not DEBUG: the user who never attached the agent is exactly the user "
                + "who will not have DEBUG enabled");
        String message = announcement.getFormattedMessage();
        assertTrue(message.contains("test="),
            "the event names the test that triggered it: " + message);
        assertTrue(message.contains("async-test-agent"),
            "the hint names the artifact that closes the gap: " + message);
    }

    @Test
    @DisplayName("a daemon-hygiene run on virtual threads says the detector cannot see anything")
    void daemonHygieneInertnessIsAnnouncedOnceAtInfo() {
        ConcurrencyRunner.DAEMON_HYGIENE_INERT_LOGGED.set(false);

        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(NarratedDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(NarratedDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        List<ILoggingEvent> announcements = appender.list.stream()
            .filter(e -> e.getFormattedMessage().startsWith("runner.detector.inert"))
            .filter(e -> e.getFormattedMessage().contains("detector=DaemonThreadHygieneDetector"))
            .toList();
        assertEquals(1, announcements.size(),
            "once per JVM, like runner.agent.absent: a suite of a thousand @AsyncTest methods "
                + "must not repeat it. Filtered by detector because more than one detector can "
                + "be inert in the same run. Got: " + events());
        ILoggingEvent announcement = announcements.get(0);
        assertSame(Level.INFO, announcement.getLevel(),
            "INFO, not DEBUG: the user reading a clean daemon-hygiene report is exactly the "
                + "user who will not have DEBUG enabled");
        String message = announcement.getFormattedMessage();
        assertTrue(message.contains("detector=DaemonThreadHygieneDetector"),
            "the event names the detector that cannot observe anything: " + message);
        assertTrue(message.contains("test="),
            "the event names the test that triggered it: " + message);
        assertTrue(message.contains("inherit"),
            "the reason names the mechanism, because that is what tells the reader it applies "
                + "to their code as well: " + message);
        assertTrue(message.contains("Executors.defaultThreadFactory"),
            "the hint names a thread this detector can still judge; an announcement that only "
                + "says 'cannot see' leaves the user with no next step: " + message);
    }

    @Test
    @DisplayName("the same run on platform threads says it too: the workers are daemon in both modes")
    void platformThreadRunsAlsoAnnounceTheDetectorIsInert() {
        ConcurrencyRunner.DAEMON_HYGIENE_INERT_LOGGED.set(false);

        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(PlatformThreadDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        List<ILoggingEvent> announcements = appender.list.stream()
            .filter(e -> e.getFormattedMessage().startsWith("runner.detector.inert"))
            .filter(e -> e.getFormattedMessage().contains("detector=DaemonThreadHygieneDetector"))
            .toList();
        assertEquals(1, announcements.size(),
            "useVirtualThreads = false used to be the documented way to make this detector work, "
                + "and stopped being one when the runner's platform workers became daemon threads "
                + "so that a deadlocked worker could not hold the JVM open (#479). A thread the "
                + "body creates inherits that flag in either mode, so the announcement belongs in "
                + "both. Got: " + events());
        assertSame(Level.INFO, announcements.get(0).getLevel(),
            "INFO, not DEBUG: the user reading a clean daemon-hygiene report is exactly the "
                + "user who will not have DEBUG enabled");
        assertTrue(announcements.get(0).getFormattedMessage().contains("workers are daemon"),
            "the reason names the runner's own workers, not the thread mode, because switching "
                + "the mode no longer changes it: " + announcements.get(0).getFormattedMessage());
    }

    @Test
    @DisplayName("a deadlock-detecting run on virtual threads says the detector cannot see the workers")

    void deadlockInertnessIsAnnouncedOnceAtInfo() {
        ConcurrencyRunner.DEADLOCK_INERT_LOGGED.set(false);

        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(NarratedDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(NarratedDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        List<ILoggingEvent> announcements = appender.list.stream()
            .filter(e -> e.getFormattedMessage().startsWith("runner.detector.inert"))
            .filter(e -> e.getFormattedMessage().contains("detector=DeadlockDetector"))
            .toList();

        // Conditional on purpose, and the condition is the contract. Since issue #367 the
        // detector reads virtual-thread cycles out of the JVM's own thread dump, on JDKs whose
        // dump names monitors. Announcing inertness there would be false; not announcing it where
        // the dump is thin would be the silent green. So the assertion is the equivalence, which
        // holds on every JDK, rather than a fixed answer that would only hold on some.
        if (DeadlockDetector.canSeeVirtualThreadDeadlocks()) {
            assertTrue(announcements.isEmpty(),
                "this JVM can read a virtual-thread deadlock out of its own thread dump, so "
                    + "calling the detector inert would be false. Got: " + events());
            return;
        }
        assertEquals(1, announcements.size(),
            "once per JVM: a suite of a thousand @AsyncTest methods must not repeat it. Got: "
                + events());
        ILoggingEvent announcement = announcements.get(0);
        assertSame(Level.INFO, announcement.getLevel(),
            "INFO, not DEBUG: a clean deadlock report is the most reassuring output this "
                + "library produces, and the user reading one will not have DEBUG enabled");
        String message = announcement.getFormattedMessage();
        assertTrue(message.contains("test="),
            "the event names the test that triggered it: " + message);
        assertTrue(message.contains("findDeadlockedThreads"),
            "the reason names the JMX call that cannot see virtual threads: " + message);
        assertTrue(message.contains("useVirtualThreads"),
            "the hint names the setting that makes the detector able to see: " + message);
    }

    @Test
    @DisplayName("the same run on platform threads makes no claim about the deadlock detector")
    void platformThreadRunsDoNotClaimTheDeadlockDetectorIsInert() {
        ConcurrencyRunner.DEADLOCK_INERT_LOGGED.set(false);

        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(PlatformThreadDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        assertTrue(events().stream().noneMatch(m -> m.contains("detector=DeadlockDetector")),
            "on platform threads findDeadlockedThreads() can close a cycle between the "
                + "workers, so claiming the detector is inert would be false. Got: " + events());
    }

    @Test
    @DisplayName("no run claims the livelock detector is inert, on either kind of worker")
    void theLivelockDetectorIsNotAnnouncedAsInert() {
        for (Class<?> dummy : List.of(NarratedDummy.class, PlatformThreadDummy.class)) {
            EngineTestKit.engine("junit-jupiter")
                .selectors(selectClass(dummy))
                .execute()
                .testEvents()
                .assertStatistics(stats -> stats.succeeded(1));
        }

        assertTrue(events().stream().noneMatch(m -> m.contains("detector=LivelockDetector")),
            "the detector classifies a timed-out round through Thread.getState(), which answers for "
                + "both kinds of worker, so an inert announcement would be false. Got: " + events());
    }

    @Test
    @DisplayName("a detector note that is not a finding reaches a passing run's log once, at INFO")
    void aNoteThatIsNotAFindingIsLoggedOnceAtInfo() {
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(UndecidedLockDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        List<ILoggingEvent> notes = appender.list.stream()
            .filter(e -> e.getFormattedMessage().startsWith("runner.detector.note"))
            .toList();
        assertEquals(1, notes.size(),
            "the undecided slot is one note, and the run analyses once, so one event however many "
                + "workers and rounds recorded it (#816). Got: " + events());
        ILoggingEvent note = notes.get(0);
        assertSame(Level.INFO, note.getLevel(),
            "INFO, not WARN: a note is not a finding, and not DEBUG: the user whose recording the "
                + "note asks to change is not running with DEBUG on");
        String message = note.getFormattedMessage();
        assertTrue(message.contains("test=undecided"), "the event names the test: " + message);
        assertTrue(message.contains("detector=SynchronizedNonFinalDetector"),
            "the event names the detector that wrote the note: " + message);
        assertTrue(message.contains("notes=1"), "and how many notes it wrote: " + message);
        assertTrue(message.contains("recordLockObject(lock, \\\"lock\\\", Holder.class, this)"),
            "the note itself, quotes escaped, with the call that decides the slot: " + message);
    }

    @Test
    @DisplayName("a detector with more notes than the cap logs the cap, and the total")
    void notesAreCappedPerDetector() {
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(ManyUndecidedLocksDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        List<String> notes = events().stream().filter(m -> m.startsWith("runner.detector.note")).toList();
        assertEquals(RunReporter.NOTE_EVENTS_PER_DETECTOR, notes.size(),
            "five undecided slots, but this is somebody else's build log: the cap, not five. Got: "
                + events());
        assertTrue(notes.stream().allMatch(m -> m.contains("notes=5")),
            "each line says how many there were, so the reader knows some were left out: " + notes);
    }

    @Test
    @DisplayName("a run whose detectors wrote no note logs no note event")
    void aRunWithoutNotesLogsNoNoteEvent() {
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(NarratedDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        assertTrue(events().stream().noneMatch(m -> m.startsWith("runner.detector.note")),
            "every detector enabled and nothing noted, so nothing new in somebody else's build "
                + "log. Got: " + events());
    }

    @Test
    @DisplayName("a note in a report that has a finding stays in the report and is not logged again")
    void aNoteBesideAFindingStaysInTheReport() {
        Throwable failure = EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(ReassignedStaticLockDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.failed(1))
            .failed().list().get(0)
            .getPayload(org.junit.platform.engine.TestExecutionResult.class).orElseThrow()
            .getThrowable().orElseThrow();

        assertTrue(failure.getMessage().contains("SynchronizedNonFinalDetector"),
            "the reassigned static lock is a finding and fails the gate as before: " + failure);
        assertTrue(events().stream().noneMatch(m -> m.startsWith("runner.detector.note")),
            "the report that carries the finding prints the note with it, so a log event would "
                + "say it twice. Got: " + events());
    }

    @Test
    @DisplayName("a worker still stuck after the grace is logged with its stack, on virtual and platform threads")
    void aStuckWorkerIsLoggedWithItsStackOnEitherThreadKind() throws Exception {
        for (Class<?> dummy : List.of(StuckVirtualDummy.class, StuckPlatformDummy.class)) {
            appender.list.clear();
            String previousGrace = System.getProperty("async-test.quiesce.grace.ms");
            String previousMultiplier = System.getProperty("async-test.timeout.multiplier");
            System.setProperty("async-test.quiesce.grace.ms", "100");
            System.setProperty("async-test.timeout.multiplier", "1");
            STUCK_RELEASE.set(new java.util.concurrent.CountDownLatch(1));
            STUCK_ENTERED.set(0);
            try {
                EngineTestKit.engine("junit-jupiter")
                    .selectors(selectClass(dummy))
                    .execute()
                    .testEvents()
                    .assertStatistics(stats -> stats.failed(1));
            } finally {
                STUCK_RELEASE.get().countDown();
                restoreProperty("async-test.quiesce.grace.ms", previousGrace);
                restoreProperty("async-test.timeout.multiplier", previousMultiplier);
            }
            assertTrue(STUCK_ENTERED.get() > 0, dummy.getSimpleName() + ": no worker reached the "
                + "stuck code before the timeout, so the run tested nothing; got " + events());
            String stuck = eventStartingWith("runner.quiesce.stuck-worker");
            assertTrue(stuck.contains("thread=async-test-worker-"), "names the worker: " + stuck);
            assertTrue(stuck.contains("ignoresInterruptsUntilReleased"),
                dummy.getSimpleName() + ": the stack must reach the body's own frame, which is what "
                    + "a user needs to see where the run hung (#1840): " + stuck);
        }
    }

    @Test
    @DisplayName("a stuck worker's stack reaches the first frame outside the JDK, however deep the JDK frames go")
    void aStuckStackReachesTheFirstFrameOutsideTheJdk() {
        List<StackTraceElement> stack = new java.util.ArrayList<>();
        for (int i = 0; i < 15; i++) {
            stack.add(new StackTraceElement("java.util.concurrent.ForkJoinPool", "signalWork", "ForkJoinPool.java", i));
        }
        stack.add(new StackTraceElement("com.example.Store", "beginTransaction", "Store.java", 42));
        for (int i = 0; i < 20; i++) {
            stack.add(new StackTraceElement("org.junit.Runner", "run", "Runner.java", i));
        }
        String frames = ConcurrencyRunner.stuckFrames(stack.toArray(StackTraceElement[]::new));

        assertTrue(frames.contains("com.example.Store.beginTransaction"),
            "a virtual worker waking another thread sits under 12 JDK frames, and the body's frame is "
                + "the one that says where the run hung (#1840): " + frames);
        assertEquals(16 + 3, frames.split("\n").length - 1,
            "past the 12-frame cut, the stack stops a few frames after the body's own: " + frames);
    }

    @Test
    @DisplayName("a short stack is printed whole, and a long one in user code is cut at 12 frames")
    void aStuckStackIsCutAtTwelveFramesOnceItIsInUserCode() {
        StackTraceElement[] shortStack = {
            new StackTraceElement("java.lang.Thread", "sleep", "Thread.java", 1),
            new StackTraceElement("com.example.Body", "run", "Body.java", 2)};
        assertEquals(2, ConcurrencyRunner.stuckFrames(shortStack).split("\n").length - 1);

        StackTraceElement[] userStack = new StackTraceElement[30];
        for (int i = 0; i < userStack.length; i++) {
            userStack[i] = new StackTraceElement("com.example.Deep", "recurse", "Deep.java", i);
        }
        assertEquals(12, ConcurrencyRunner.stuckFrames(userStack).split("\n").length - 1);
    }

    private static void restoreProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }

    /** Released by the test once the run has failed, so its stuck workers end. */
    private static final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch>
        STUCK_RELEASE = new java.util.concurrent.atomic.AtomicReference<>(new java.util.concurrent.CountDownLatch(0));

    /** How many workers reached {@link #ignoresInterruptsUntilReleased}. */
    private static final AtomicInteger STUCK_ENTERED = new AtomicInteger();

    @Test
    @DisplayName("a permit a stuck worker still holds when its round times out is not reported as leaked (#1841)")
    void aPermitHeldByAStuckWorkerIsNotALeak() {
        String previousGrace = System.getProperty("async-test.quiesce.grace.ms");
        String previousMultiplier = System.getProperty("async-test.timeout.multiplier");
        System.setProperty("async-test.quiesce.grace.ms", "100");
        System.setProperty("async-test.timeout.multiplier", "1");
        STUCK_RELEASE.set(new java.util.concurrent.CountDownLatch(1));
        STUCK_ENTERED.set(0);
        List<Throwable> failures = new java.util.ArrayList<>();
        try {
            EngineTestKit.engine("junit-jupiter")
                .selectors(selectClass(StuckHoldingAPermitDummy.class))
                .execute()
                .testEvents()
                .failed()
                .stream()
                .forEach(event -> event.getPayload(org.junit.platform.engine.TestExecutionResult.class)
                    .flatMap(org.junit.platform.engine.TestExecutionResult::getThrowable)
                    .ifPresent(failures::add));
        } finally {
            STUCK_RELEASE.get().countDown();
            restoreProperty("async-test.quiesce.grace.ms", previousGrace);
            restoreProperty("async-test.timeout.multiplier", previousMultiplier);
        }
        assertEquals(1, failures.size(), "the run times out: " + failures);
        assertTrue(STUCK_ENTERED.get() > 0, "a worker reached the stuck code while holding its permit");
        String message = failures.get(0).getMessage();
        assertTrue(!message.contains("SemaphoreMisuseDetector"),
            "both workers were stopped inside try, before the finally that releases, so the "
                + "permits they hold are not leaked: " + message);
    }

    @Test
    void aLockHeldByAStuckWorkerIsNotALeak() {
        String previousGrace = System.getProperty("async-test.quiesce.grace.ms");
        String previousMultiplier = System.getProperty("async-test.timeout.multiplier");
        System.setProperty("async-test.quiesce.grace.ms", "100");
        System.setProperty("async-test.timeout.multiplier", "1");
        STUCK_RELEASE.set(new java.util.concurrent.CountDownLatch(1));
        STUCK_ENTERED.set(0);
        List<Throwable> failures = new java.util.ArrayList<>();
        List<String> reports = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (se.deversity.asynctest.AsyncTestListenerRegistry.Registration ignored =
                 se.deversity.asynctest.AsyncTestListenerRegistry.registerScoped(new se.deversity.asynctest.AsyncTestListener() {
                     @Override
                     public void onDetectorReport(String detectorName, String report) {
                         if (detectorName.contains("LockLeak")) {
                             reports.add(report);
                         }
                     }
                 })) {
            EngineTestKit.engine("junit-jupiter")
                .selectors(selectClass(StuckHoldingALockDummy.class))
                .execute()
                .testEvents()
                .failed()
                .stream()
                .forEach(event -> event.getPayload(org.junit.platform.engine.TestExecutionResult.class)
                    .flatMap(org.junit.platform.engine.TestExecutionResult::getThrowable)
                    .ifPresent(failures::add));
        } finally {
            STUCK_RELEASE.get().countDown();
            restoreProperty("async-test.quiesce.grace.ms", previousGrace);
            restoreProperty("async-test.timeout.multiplier", previousMultiplier);
        }
        assertEquals(1, failures.size(), "the run times out: " + failures);
        assertTrue(STUCK_ENTERED.get() > 0, "a worker reached the stuck code while holding the lock");
        String report = String.join("\n", reports);
        assertTrue(report.contains("currently held"),
            "the lock leak report reached the listener, and a held lock is still context on a stuck run: " + report);
        assertTrue(!report.contains("potential leaks"),
            "the worker was stopped inside try, before the finally that unlocks, so the lock it "
                + "holds is not leaked (#1849): " + report);
        assertTrue(report.contains("opened in the timed-out round"),
            "the report says a hold was left out of the count: " + report);
    }

    private static final java.util.concurrent.locks.ReentrantLock STUCK_LOCK =
            new java.util.concurrent.locks.ReentrantLock();

    /** Holds a lock while stuck, and would unlock it in finally (#1849). */
    static class StuckHoldingALockDummy {
        @AsyncTest(threads = 2, invocations = 1, timeoutMs = 3_000, includes = DetectorType.LOCK_LEAKS)
        void holdsALock() throws InterruptedException {
            // Interruptibly, so the worker that waits here is freed by the runner's interrupt and
            // does not outlive the test and touch the next one's latch.
            STUCK_LOCK.lockInterruptibly();
            AsyncTestContext.lockLeakDetector().recordLockAcquired(STUCK_LOCK, "lock");
            try {
                ignoresInterruptsUntilReleased();
            } finally {
                STUCK_LOCK.unlock();
                AsyncTestContext.lockLeakDetector().recordLockReleased(STUCK_LOCK, "lock");
            }
        }
    }

    private static final java.util.concurrent.Semaphore PERMITS = new java.util.concurrent.Semaphore(2);

    /** Holds a permit while stuck, and would release it in finally: RDF4J's reader slots (#1841). */
    static class StuckHoldingAPermitDummy {
        @AsyncTest(threads = 2, invocations = 1, timeoutMs = 3_000, includes = DetectorType.SEMAPHORE)
        void holdsAPermit() throws InterruptedException {
            PERMITS.acquire();
            AsyncTestContext.semaphoreMisuseDetector().recordAcquire(PERMITS, "permits");
            try {
                ignoresInterruptsUntilReleased();
            } finally {
                PERMITS.release();
                AsyncTestContext.semaphoreMisuseDetector().recordRelease(PERMITS, "permits");
            }
        }
    }

    /** Blocks in code that ignores interrupts, so the worker outlives the runner's quiesce grace. */
    static void ignoresInterruptsUntilReleased() {
        STUCK_ENTERED.incrementAndGet();
        java.util.concurrent.CountDownLatch release = STUCK_RELEASE.get();
        long cap = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < cap) {
            try {
                if (release.await(20, TimeUnit.MILLISECONDS)) {
                    return;
                }
            } catch (InterruptedException ignored) {
                // Deliberately swallowed: shutdownNow() must not be able to stop this worker.
            }
        }
    }

    /**
     * A body stuck past its timeout on the default virtual workers. The timeout leaves room for the
     * workers to start: one interrupted before it reaches the body ends at once and is never stuck.
     */
    static class StuckVirtualDummy {
        @AsyncTest(threads = 2, invocations = 1, timeoutMs = 3_000)
        void stuck() {
            ignoresInterruptsUntilReleased();
        }
    }

    /** The same body on platform workers. */
    static class StuckPlatformDummy {
        @AsyncTest(threads = 2, invocations = 1, timeoutMs = 3_000,
            useVirtualThreads = false)
        void stuck() {
            ignoresInterruptsUntilReleased();
        }
    }

    /** Runs under the extension so the narrative is produced by the real code path. */
    static class BareDummy {
        private final AtomicInteger counter = new AtomicInteger();

        @AsyncTest(threads = 2, invocations = 1)
        void bare() {
            counter.incrementAndGet();
        }
    }

    static class NarratedDummy {
        private final AtomicInteger counter = new AtomicInteger();

        @AsyncTest(threads = 3, invocations = 2, detectAll = true)
        void narrated() {
            counter.incrementAndGet();
        }
    }

    /** Two workers, one explicit point each, under a controlled schedule with a fixed seed. */
    static class PerturbedDummy {
        private int counter;

        @AsyncTest(threads = 2, invocations = 2, perturb = true)
        void perturbed() {
            int read = counter;
            AsyncTestContext.schedulePoint();
            counter = read + 1;
        }
    }

    static class ControlledDummy {
        private int counter;

        @AsyncTest(threads = 2, invocations = 2, controlledSchedule = true, replaySeed = 11)
        void controlled() {
            int read = counter;
            AsyncTestContext.schedulePoint();
            counter = read + 1;
        }
    }

    /** The same run with the virtual-thread executor turned off. */
    static class PlatformThreadDummy {
        private final AtomicInteger counter = new AtomicInteger();

        @AsyncTest(threads = 2, invocations = 1, useVirtualThreads = false, detectAll = true)
        void onPlatformThreads() {
            counter.incrementAndGet();
        }
    }

    /** A lock of one's own per worker, in a non-final instance field, recorded without the instance. */
    static final class Holder {
        private Object lock = new Object();
        private int count;
    }

    /** Several monitors on one slot recorded without an owner: undecided, a note and no finding. */
    static class UndecidedLockDummy {
        @AsyncTest(threads = 3, invocations = 2, includes = DetectorType.SYNCHRONIZED_NON_FINAL)
        void undecided() {
            Holder holder = new Holder();
            AsyncTestContext.synchronizedNonFinalDetector().recordLockObject(holder.lock, "lock", Holder.class);
            synchronized (holder.lock) {
                holder.count++;
            }
        }
    }

    /** Five undecided slots in one run, more than the per-detector cap. */
    static class ManyUndecidedLocksDummy {
        @AsyncTest(threads = 2, invocations = 1, includes = DetectorType.SYNCHRONIZED_NON_FINAL)
        void many() {
            Holder holder = new Holder();
            for (int slot = 0; slot < 5; slot++) {
                AsyncTestContext.synchronizedNonFinalDetector()
                    .recordLockObject(holder.lock, "lock" + slot, Holder.class);
            }
        }
    }

    /** The same undecided slot beside a reassigned static lock, which is a finding. */
    static class ReassignedStaticLockDummy {
        private static Object lock = new Object();

        @AsyncTest(threads = 3,
                invocations = 2,
                failOn = FailOn.LOW,
                includes = DetectorType.SYNCHRONIZED_NON_FINAL)
        void reassigned() {
            Object mine = new Object();
            lock = mine;
            AsyncTestContext.synchronizedNonFinalDetector()
                .recordLockObject(mine, "lock", ReassignedStaticLockDummy.class);
            Holder holder = new Holder();
            AsyncTestContext.synchronizedNonFinalDetector().recordLockObject(holder.lock, "lock", Holder.class);
        }
    }

    /** The single note event a passing run of {@code dummy} logs for {@code detector}. */
    private String theOneNoteOf(Class<?> dummy, String detector) {
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(dummy))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        List<ILoggingEvent> notes = appender.list.stream()
            .filter(e -> e.getFormattedMessage().startsWith("runner.detector.note"))
            .toList();
        assertEquals(1, notes.size(),
            "one note, logged once per run however many workers and rounds recorded it (#816). Got: "
                + events());
        assertSame(Level.INFO, notes.get(0).getLevel(), "a note is not a finding, so INFO, never WARN");
        String message = notes.get(0).getFormattedMessage();
        assertTrue(message.contains("detector=" + detector + " notes=1 note=\""),
            "the event names the detector and the one note it wrote: " + message);
        return message;
    }

    @Test
    @DisplayName("a condition registered without its lock and left waiting is noted in a passing run")
    void aConditionRegisteredWithoutItsLockIsNoted() {
        String message = theOneNoteOf(LockLessConditionDummy.class, "ConditionVariableDetector");
        assertTrue(message.contains("registered without its lock")
                && message.contains("registerCondition(lock, condition, ready, name)"),
            "the note names the registration that lets the lock confirm the waits: " + message);
    }

    @Test
    @DisplayName("an exchange end recorded with no start is noted in a passing run")
    void anExchangeEndWithNoStartIsNoted() {
        String message = theOneNoteOf(EndWithoutStartDummy.class, "ExchangerDetector");
        assertTrue(message.contains("note=\"swap: 4 end(s)")
                && message.contains("record the start and the end on the calling thread"),
            "the note names the exchanger, counts the ends and says how to record them: " + message);
    }

    @Test
    @DisplayName("waits recorded with no lock named are noted once in a passing run")
    void lockLessStarvationWaitsAreNotedOnce() {
        String message = theOneNoteOf(LockLessStarvationDummy.class, "ReentrantLockDetector");
        assertTrue(message.contains("note=\"4 wait(s)")
                && message.contains("recordStarvation(lock, threadName, waitTimeMs)"),
            "four recorded waits are one note that counts them and names the overload that judges "
                + "them, not four lines: " + message);
    }

    /** A condition registered without its lock; each worker records an await it then skips. */
    static class LockLessConditionDummy {
        static final ReentrantLock LOCK = new ReentrantLock();
        static final Condition READY = LOCK.newCondition();

        @AsyncTest(threads = 2,
                invocations = 2,
                useVirtualThreads = true,
                includes = DetectorType.CONDITION_VARIABLES)
        void lockLess() {
            ConditionVariableDetector monitor = AsyncTestContext.conditionVariableDetector();
            monitor.registerCondition(READY, "ready");
            monitor.recordAwait(READY, "ready"); // recorded before the predicate check, which held
        }
    }

    /** Pairs of workers exchange and record the completion, but never the start. */
    static class EndWithoutStartDummy {
        static final Exchanger<String> EXCHANGER = new Exchanger<>();

        @AsyncTest(threads = 2, invocations = 2, includes = DetectorType.EXCHANGER)
        void endOnly() throws Exception {
            String received = EXCHANGER.exchange("mine", 10, TimeUnit.SECONDS);
            AsyncTestContext.exchangerDetector().recordExchangeComplete(EXCHANGER, "swap", received);
        }
    }

    /** Each worker times its wait for a lock and records it with no lock named. */
    static class LockLessStarvationDummy {
        static final ReentrantLock LOCK = new ReentrantLock();

        @AsyncTest(threads = 2, invocations = 2, includes = DetectorType.REENTRANT_LOCK)
        void timed() {
            long start = System.nanoTime();
            LOCK.lock();
            try {
                long waitedMs = Math.max(1, (System.nanoTime() - start) / 1_000_000);
                AsyncTestContext.reentrantLockDetector().recordStarvation(Thread.currentThread().getName(), waitedMs);
            } finally {
                LOCK.unlock();
            }
        }
    }

    @Test
    @DisplayName("agent events on threads no worker started are counted per test at INFO (#500)")
    void unattributedTelemetryIsAnnouncedPerTest() {
        // What AsyncTestAgent.premain does when -javaagent is present.
        TelemetryRegistry.start();
        try {
            EngineTestKit.engine("junit-jupiter")
                .selectors(selectClass(UnattributedTelemetryDummy.class))
                .execute()
                .testEvents()
                .assertStatistics(stats -> stats.succeeded(1));
        } finally {
            TelemetryRegistry.stop();
        }

        List<ILoggingEvent> lines = appender.list.stream()
            .filter(e -> e.getFormattedMessage().startsWith("runner.telemetry.unattributed"))
            .toList();
        assertEquals(1, lines.size(), "one event per test, after the bridge is drained: " + events());
        assertSame(Level.INFO, lines.get(0).getLevel(), "an observation about this body, so INFO");
        assertTrue(lines.get(0).getFormattedMessage().startsWith("runner.telemetry.unattributed test=unattributed events="),
            "the event names the test and counts the events it could not attribute: " + lines.get(0).getFormattedMessage());
    }

    @Test
    @DisplayName("array accesses past the tracked bound are counted per test at INFO (#1262)")
    void untrackedArrayAccessesAreAnnouncedPerTest() {
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(UntrackedArrayDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        List<ILoggingEvent> lines = appender.list.stream()
            .filter(e -> e.getFormattedMessage().startsWith("runner.telemetry.arrays-untracked"))
            .toList();
        assertEquals(1, lines.size(), "one event per test: " + events());
        assertSame(Level.INFO, lines.get(0).getLevel(), "an observation about this body, so INFO");
        assertTrue(lines.get(0).getFormattedMessage().startsWith(
                "runner.telemetry.arrays-untracked test=untracked accesses=2 tracked="
                    + TelemetryRegistry.MAX_TRACKED_ARRAY_INDEX + " "),
            "two workers, one write past the bound each: " + lines.get(0).getFormattedMessage());
    }

    @Test
    @DisplayName("locks a full per-thread lockset dropped are counted per test at INFO (#2065)")
    void locksDroppedFromAFullLocksetAreAnnouncedPerTest() {
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(OverflowingLocksetDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        List<ILoggingEvent> lines = appender.list.stream()
            .filter(e -> e.getFormattedMessage().startsWith("runner.telemetry.lockset-overflow"))
            .toList();
        assertEquals(1, lines.size(), "one event per test: " + events());
        assertSame(Level.INFO, lines.get(0).getLevel(), "an observation about this body, so INFO");
        assertTrue(lines.get(0).getFormattedMessage().startsWith(
                "runner.telemetry.lockset-overflow test=overflowing acquisitions=2 max=64 "),
            "two workers, 65 nested locks each: the 65th is the one each drops, so 64 fit: "
                + lines.get(0).getFormattedMessage());
    }

    @Test
    @DisplayName("a run whose locksets never filled says nothing about them (#2065)")
    void aRunWithinTheLocksetBoundSaysNothing() {
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(NarratedDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        assertTrue(events().stream().noneMatch(m -> m.startsWith("runner.telemetry.lockset-overflow")),
            "no drop, no line: " + events());
    }

    @Test
    @DisplayName("a pool that cannot say where an object is, is named once per test at INFO (#2211)")
    void anUnreadablePoolIsAnnouncedPerTest() {
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(UnreadablePoolDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        List<ILoggingEvent> lines = appender.list.stream()
            .filter(e -> e.getFormattedMessage().startsWith("runner.telemetry.pool-unreadable"))
            .toList();
        assertEquals(1, lines.size(), "one event per test, whatever the number of uses: " + events());
        assertSame(Level.INFO, lines.get(0).getLevel(), "an observation about this body, so INFO");
        assertTrue(lines.get(0).getFormattedMessage().startsWith(
                "runner.telemetry.pool-unreadable test=usesWhatItReturned pool="
                    + UnreadablePoolDummy.Pool.class.getName() + " "),
            "the event names the test and the pool: " + lines.get(0).getFormattedMessage());
    }

    @Test
    @DisplayName("a run that asked no unreadable pool says nothing about pools (#2211)")
    void aRunWithoutAnUnreadablePoolSaysNothing() {
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(NarratedDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        assertTrue(events().stream().noneMatch(m -> m.startsWith("runner.telemetry.pool-unreadable")),
            "no unreadable pool, no line: " + events());
    }

    @Test
    @DisplayName("an atomic holder whose fields cannot be opened is named once per test at INFO (#2100)")
    void anUnreadableAtomicHolderIsAnnouncedPerTest() {
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(UnreadableAtomicHolderDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        List<ILoggingEvent> lines = appender.list.stream()
            .filter(e -> e.getFormattedMessage().startsWith("runner.telemetry.atomic-holder-unreadable"))
            .toList();
        assertEquals(1, lines.size(), "one event per test, whatever the number of writes: " + events());
        assertSame(Level.INFO, lines.get(0).getLevel(), "an observation about this body, so INFO");
        assertTrue(lines.get(0).getFormattedMessage().startsWith(
                "runner.telemetry.atomic-holder-unreadable test=publishes holder=java.util.concurrent.Phaser "),
            "the event names the test and the holder: " + lines.get(0).getFormattedMessage());
    }

    @Test
    @DisplayName("a run that met no unreadable atomic holder says nothing about one (#2100)")
    void aRunWithoutAnUnreadableAtomicHolderSaysNothing() {
        EngineTestKit.engine("junit-jupiter")
            .selectors(selectClass(NarratedDummy.class))
            .execute()
            .testEvents()
            .assertStatistics(stats -> stats.succeeded(1));

        assertTrue(events().stream().noneMatch(m -> m.startsWith("runner.telemetry.atomic-holder-unreadable")),
            "no unreadable holder, no line: " + events());
    }

    /**
     * Publishes a state the way a woven compareAndSet does, then writes a volatile field of a
     * {@code Phaser}, whose {@code AtomicReference} fields java.base does not open to the library.
     */
    static class UnreadableAtomicHolderDummy {
        @AsyncTest(threads = 2, invocations = 2, includes = DetectorType.ATOMIC_NON_ATOMIC_UPDATE)
        void publishes() {
            var detector = se.deversity.asynctest.AsyncTestContext.atomicNonAtomicUpdateDetector();
            se.deversity.asynctest.diagnostics.AtomicNonAtomicUpdateDetector.fieldsWoven();
            java.util.concurrent.atomic.AtomicReference<String> state = new java.util.concurrent.atomic.AtomicReference<>("OPEN");
            detector.agentPublished(state, "OPEN");
            se.deversity.asynctest.diagnostics.AtomicNonAtomicUpdateDetector.volatileWritten(
                    new java.util.concurrent.Phaser(), "java.util.concurrent.Phaser.state");
        }
    }

    /** Uses an object after returning it to a pool that keeps no table the library knows. */
    static class UnreadablePoolDummy {
        /** Named as commons-pool2 names its pool, through its superclass, with no {@code allObjects}. */
        static final class Pool
                extends com.example.pool2fixture.shaded.org.apache.commons.pool2.impl.GenericObjectPool {
        }

        private static final Pool POOL = new Pool();

        @AsyncTest(threads = 2, invocations = 2, includes = DetectorType.POOLED_OBJECT_USE_AFTER_RETURN)
        void usesWhatItReturned() {
            Object conn = new Object();
            AgentPoolHooks.taken(conn, POOL);
            AgentPoolHooks.offered(conn, POOL);
            AgentPoolHooks.accessed(conn, false, "Conn.rows");
        }
    }

    /** Each worker nests 65 distinct locks, one past the per-thread bound, and releases them. */
    static class OverflowingLocksetDummy {
        @AsyncTest(threads = 2, invocations = 1, includes = DetectorType.ATOMICITY_VIOLATIONS)
        void overflowing() {
            Object[] locks = new Object[65];
            for (int i = 0; i < locks.length; i++) {
                locks[i] = new Object();
                se.deversity.asynctest.diagnostics.HeldLocks.acquired(locks[i]);
            }
            for (int i = locks.length - 1; i >= 0; i--) {
                se.deversity.asynctest.diagnostics.HeldLocks.released(locks[i]);
            }
        }
    }

    /** Each worker publishes one access as if from a thread no worker started or handed work to. */
    static class UnattributedTelemetryDummy {
        @AsyncTest(threads = 2, invocations = 1, includes = DetectorType.ATOMICITY_VIOLATIONS)
        void unattributed() {
            TelemetryRegistry.recordAccess(Long.MAX_VALUE, "Elsewhere.field", true);
        }
    }

    /** Each worker writes one int element past the first {@code MAX_TRACKED_ARRAY_INDEX}. */
    static class UntrackedArrayDummy {
        private static final int IASTORE = 0;

        @AsyncTest(threads = 2, invocations = 1, includes = DetectorType.ATOMICITY_VIOLATIONS)
        void untracked() {
            int[] wide = new int[TelemetryRegistry.MAX_TRACKED_ARRAY_INDEX + 1];
            TelemetryRegistry.arrayWrite(wide, TelemetryRegistry.MAX_TRACKED_ARRAY_INDEX, IASTORE);
        }
    }
}
