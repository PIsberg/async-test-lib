package se.deversity.asynctest.runner;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestListenerRegistry;
import se.deversity.asynctest.diagnostics.DeadlockDetector;
import se.deversity.asynctest.diagnostics.DetectorDefaultSeverity;
import se.deversity.asynctest.diagnostics.DetectorTrust;
import se.deversity.asynctest.diagnostics.GradedFindings;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.JfrPinningStream;
import se.deversity.asynctest.diagnostics.ThreadDumpSweep;
import se.deversity.asynctest.diagnostics.TrustTier;
import se.deversity.asynctest.diagnostics.SiteCapture;
import se.deversity.asynctest.report.Baseline;
import se.deversity.asynctest.telemetry.ControlledSchedule;
import se.deversity.asynctest.telemetry.ScheduleGaps;
import se.deversity.asynctest.telemetry.TelemetryRegistry;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * What a run says about itself: the detector reports and their trust banner, the {@code failOn}
 * gate on a passing run, and the report and error a failing or timed-out run ends with.
 *
 * <p>Split from {@link ConcurrencyRunner}, which decides how a run executes; this class decides
 * what it reports. It runs on the runner thread once the workers have finished or been quiesced,
 * so the detector state it reads is no longer being written.
 *
 * <p>It logs under the {@code ConcurrencyRunner} logger name: the {@code runner.*} events are a
 * pinned contract ({@code ConcurrencyRunnerLogContractTest}), and builds set log levels by that
 * name, so the split must not move a single event to a new logger.
 */
final class RunReporter {

    private static final Logger log = LoggerFactory.getLogger(ConcurrencyRunner.class);

    /**
     * {@code -Dasync-test.report.full=true} prints PROMPT and ADVISORY reports in full on a
     * passing run; by default each is one line (see {@link #analyzeAndGate}).
     */
    static final String FULL_REPORT_PROPERTY = "async-test.report.full";

    private static final int FOLDED_HEADLINE_LIMIT = 160;

    /** At most this many {@code runner.detector.note} events per detector per run. */
    static final int NOTE_EVENTS_PER_DETECTOR = 3;

    private RunReporter() {
    }

    /**
     * Post-run detector analysis for tests whose body passed.
     *
     * <p>Before 1.7.0 detector findings were only reported when the test body had
     * already failed or timed out; a passing test never surfaced findings. This
     * method closes that gap: every enabled detector is analyzed, findings are
     * printed and fired to listeners, and findings at or above
     * {@link AsyncTestConfig#failOn} fail the test — unless suppressed by the
     * baseline file ({@code -Dasync-test.baseline=<path>}) or recorded to it in
     * update mode ({@code -Dasync-test.baseline.update=true}).
     *
     * <p>On the console, a block none of whose findings is FACT or VERDICT grade prints as one
     * line ({@link #foldedLine}) unless {@value #FULL_REPORT_PROPERTY} is {@code true} or the
     * block fails the run. A detectAll run enables every detector, and printed in full those
     * blocks buried the findings the library stands behind. Listeners get the full text always.
     *
     * <p>Only called on the success path (see {@link ConcurrencyRunner#execute}); failure/timeout paths
     * call {@link #printPhase2Reports} directly and never reach the failOn gate below.
     */
    static void analyzeAndGate(AsyncTestConfig config,
                                       Method testMethod,
                                       Phase2Analysis phase2Analysis) {
        WovenElsewhere.announce(testMethod.getDeclaringClass());
        Map<String, String> reports = new LinkedHashMap<>();
        for (Map.Entry<String, String> finding : phase2Analysis.get().entrySet()) {
            reports.putIfAbsent(finding.getKey(), "\n" + finding.getValue());
        }
        if (reports.isEmpty()) {
            announceCleanRunModes(config);
            return;
        }

        reportAndGate(config, testMethod, reports, phase2Analysis.grades(), phase2Analysis.severities(),
                phase2Analysis.messages(), true);
    }

    /**
     * {@return the line naming the agent {@code includes=} entries that have woven no class so far,
     * or the empty string when there are none} (#2044, #2066)
     *
     * @param testName  the test whose run ended, for the reader to place the line
     * @param unmatched the entries, each handed out once per JVM by the registry
     */
    static String unmatchedIncludesLine(String testName, List<String> unmatched) {
        if (unmatched.isEmpty()) {
            return "";
        }
        StringBuilder entries = new StringBuilder();
        for (String include : unmatched) {
            entries.append(entries.length() == 0 ? "" : ", ").append("includes=").append(include);
        }
        return "[AsyncTest] After " + testName + " the agent has woven no class under " + entries
                + ", so nothing from it was analysed; check the entry against the package of the code"
                + " under test. Printed once per entry per JVM.";
    }

    /** Whether {@link #announceCleanRunModes} has printed in this JVM. */
    private static final AtomicBoolean CLEAN_RUN_MODES_ANNOUNCED = new AtomicBoolean();

    /**
     * Prints, once per JVM, which analysing agent options a clean run went without (#2045).
     *
     * <p>On {@code System.err} beside the reports, not through the logger, so a build that binds a
     * no-op logger still sees it, and only for a clean run: a run with findings already says what
     * the mode missed in each finding's note.
     */
    private static void announceCleanRunModes(AsyncTestConfig config) {
        Set<String> off = TelemetryRegistry.agentOptionsNotSet();
        String hint = cleanRunModeHint(off);
        if (!hint.isEmpty() && CLEAN_RUN_MODES_ANNOUNCED.compareAndSet(false, true)) {
            System.err.println(hint);
        }
        String slower = slowerCodeHint(config, TelemetryRegistry.agentArguments() != null && !off.contains("fields"));
        if (!slower.isEmpty() && SLOWER_CODE_ANNOUNCED.compareAndSet(false, true)) {
            System.err.println(slower);
        }
    }

    /** Whether {@link #slowerCodeHint} has printed in this JVM. */
    private static final AtomicBoolean SLOWER_CODE_ANNOUNCED = new AtomicBoolean();

    /**
     * {@return the line saying that a clean run with {@code fields=true} may have been too slow to race, or the empty
     * string for a run without it or one that already has an answer to that} (#2334)
     *
     * @param fieldsWoven whether the agent wove field accesses
     */
    static String slowerCodeHint(AsyncTestConfig config, boolean fieldsWoven) {
        if (!fieldsWoven || config.controlledSchedule || config.uninstrumentedRounds > 0) {
            return "";
        }
        return "[AsyncTest] No findings, with fields=true. The woven code is slower, which can keep a race from happening"
                + " that the test's own assertions would catch. uninstrumentedRounds = N on the @AsyncTest, or"
                + " -Dasync-test.uninstrumentedRounds=N for all of them, adds rounds without the agent's code;"
                + " controlledSchedule = true decides the interleavings itself. Printed once per JVM.";
    }

    /**
     * {@return the clean-run line naming what {@code off}, the agent options a run went without,
     * leave unanalysed, or the empty string when none is off}
     */
    static String cleanRunModeHint(Set<String> off) {
        List<String> missed = new ArrayList<>();
        if (off.contains("fields")) {
            missed.add("fields=true (plain field reads and writes outside getters and setters)");
        }
        if (off.contains("collections")) {
            // With fields=true the lock calls were analysed (#1869).
            missed.add(off.contains("fields") ? "collections=true (collection calls, lock calls and swallowed interrupts)"
                    : "collections=true (collection calls and swallowed interrupts)");
        }
        if (missed.isEmpty()) {
            return "";
        }
        return "[AsyncTest] No findings, but the agent ran without " + String.join(" and ", missed)
                + "; those were not analysed. Add them to the -javaagent arguments to check."
                + " Printed once per JVM.";
    }

    /** Whether {@link #announceAgentArguments} has printed in this JVM. */
    static final AtomicBoolean AGENT_ARGUMENTS_ANNOUNCED = new AtomicBoolean();

    /** Prints, once per JVM, the agent arguments the first full reports were made with (#2047). */
    private static void announceAgentArguments() {
        String line = agentArgumentsLine(TelemetryRegistry.agentArguments());
        if (!line.isEmpty() && AGENT_ARGUMENTS_ANNOUNCED.compareAndSet(false, true)) {
            System.err.println(line);
        }
    }

    /**
     * {@return the line saying how to attach the agent so that a rerun reports the same, or the empty
     * string when no agent is attached}
     *
     * @param arguments what {@link TelemetryRegistry#agentArguments()} answered
     */
    static String agentArgumentsLine(@Nullable String arguments) {
        if (arguments == null) {
            return "";
        }
        return "[AsyncTest] The agent made the reports above "
                + (arguments.isBlank() ? "with no arguments; to see them again, attach it with -javaagent:<async-test-agent jar>"
                        : "with the arguments " + arguments + " ; to see them again, attach it with"
                                + " -javaagent:<async-test-agent jar>=" + arguments)
                + " . Printed once per JVM.";
    }

    /**
     * {@link #analyzeAndGate}'s reporting half, for any set of reports: prints each, hands it to the
     * listeners, and, when {@code gate} is set, fails the test on the ones at or above failOn that
     * no baseline accepts. {@link ConcurrencyRunner#afterTeardown} reuses it for the verdicts held past
     * {@code @AfterEach}, ungated when the run had already failed.
     */
    static void reportAndGate(AsyncTestConfig config, Method testMethod, Map<String, String> reports,
                                      Map<String, List<GradedFindings.Grade>> graded,
                                      Map<String, IssueSeverity> structured,
                                      Map<String, List<String>> findingMessages, boolean gate) {
        String testId = testMethod.getDeclaringClass().getName() + "#" + ConcurrencyRunner.displayNameOf(testMethod);
        Baseline baseline = Baseline.fromSystemProperties();

        boolean fingerprinting = baseline.size() > 0 || Baseline.updateMode();
        boolean fullReports = Boolean.getBoolean(FULL_REPORT_PROPERTY);
        int folded = 0;
        boolean inFull = false;
        int suppressed = 0;
        List<String> failing = new ArrayList<>();
        Map<String, List<String>> failingFingerprints = new LinkedHashMap<>();
        // A listener that fails the test on purpose (StrictModeListener) is held until every report
        // has reached every listener, then thrown once below (#1579).
        List<AssertionError> strict;
        @Nullable List<AssertionError> outerStrict = AsyncTestListenerRegistry.holdListenerAssertions();
        try {
            for (Map.Entry<String, String> e : reports.entrySet()) {
                List<GradedFindings.Grade> grades = graded.getOrDefault(e.getKey(), List.of());
                List<String> fingerprints = fingerprinting
                        ? baseline.fingerprintsOf(e.getValue(), grades) : List.of();
                List<String> uncovered = new ArrayList<>();
                for (String fingerprint : fingerprints) {
                    if (!baseline.covers(testId, e.getKey(), fingerprint)) {
                        uncovered.add(fingerprint);
                    }
                }
                if (fingerprinting && uncovered.isEmpty()) {
                    suppressed++;
                    continue;
                }
                if (baseline.contains(testId, e.getKey())) {
                    // An entry from before findings had fingerprints: it still accepts the whole
                    // detector, but the user is told it is now hiding something it was not recorded for.
                    suppressed++;
                    log.info("baseline.detector-wide.suppressed test={} detector={} uncovered={} "
                            + "hint=\"a detector-wide baseline entry hides findings it was not recorded for; "
                            + "delete that line and rerun with -D{}=true to accept only the current ones\"",
                        testId, e.getKey(), uncovered.size(), Baseline.UPDATE_PROPERTY);
                    continue;
                }
                // Gate only on what the baseline does not already accept: a covered verdict must not
                // fail the run because a new prompt beside it made the block print.
                List<GradedFindings.Grade> gated = grades.isEmpty() || !fingerprinting ? grades
                        : grades.stream().filter(g -> uncovered.contains(baseline.fingerprintOf(g.summary()))).toList();
                IssueSeverity structuredSeverity = structured.get(e.getKey());
                boolean trips = gate && trips(config, e.getKey(), e.getValue(), structuredSeverity, gated);
                // A block that fails the run always prints in full: the assertion says "full reports above".
                if (!fullReports && !trips && foldsOnConsole(e.getKey(), grades)) {
                    System.err.println(foldedLine(e.getKey(), e.getValue(), grades,
                            findingMessages.getOrDefault(e.getKey(), List.of())));
                    folded++;
                } else {
                    System.err.println(trustBanner(e.getKey(), grades));
                    System.err.println(onConsole(e.getValue()));
                    inFull = true;
                }
                AsyncTestListenerRegistry.fireDetectorReport(e.getKey(), e.getValue(), structuredSeverity, grades);
                if (trips) {
                    failing.add(e.getKey());
                    failingFingerprints.put(e.getKey(), fingerprints);
                }
            }
        } finally {
            strict = AsyncTestListenerRegistry.releaseListenerAssertions(outerStrict);
        }
        if (inFull) {
            announceAgentArguments();
        }
        if (folded > 0) {
            System.err.println("[AsyncTest] " + folded + " PROMPT/ADVISORY report(s) shown as one line each;"
                    + " rerun with -D" + FULL_REPORT_PROPERTY + "=true to print them in full");
        }
        if (suppressed > 0) {
            log.info("[AsyncTest] {} baselined finding(s) suppressed for {}", suppressed, testId);
        }
        if (failing.isEmpty()) {
            throwHeld(strict);
            return;
        }

        if (Baseline.updateMode()) {
            int added = Baseline.record(testId, failingFingerprints);
            log.warn("[AsyncTest] Baseline update mode: recorded {} finding(s) for {} instead of failing",
                    added, testId);
            throwHeld(strict);
            return;
        }

        AssertionError error = new AssertionError(
            "[AsyncTest] " + failing.size() + " detector finding(s) at or above failOn=" + config.failOn
            + " for " + testId + ": " + String.join(", ", failing)
            + ". Full reports above. To accept known findings, run with -D" + Baseline.PATH_PROPERTY
            + "=<file> (add -D" + Baseline.UPDATE_PROPERTY + "=true once to record them).");
        // The gate is the run's own verdict, so it is the failure; a listener's comes with it.
        strict.forEach(error::addSuppressed);
        AsyncTestListenerRegistry.fireTestFailed(error);
        throw error;
    }

    /** Throws the first of the listener errors held during delivery, the rest suppressed on it (#1579). */
    private static void throwHeld(List<AssertionError> held) {
        if (held.isEmpty()) {
            return;
        }
        AssertionError first = held.get(0);
        for (int i = 1; i < held.size(); i++) {
            first.addSuppressed(held.get(i));
        }
        throw first;
    }

    /** Prints a line of the runner's own to stderr, where the failure report goes; {@code null} prints none. */
    static void printLine(@Nullable String line) {
        if (line != null) {
            System.err.println(line);
        }
    }

    /** Prints who ran when in a round of {@code schedule} (#2337); nothing for a round without one, or that never changed hands. */
    static void printInterleaving(@Nullable ControlledSchedule schedule) {
        String ran = schedule == null ? null : schedule.interleaving();
        printLine(ran == null ? null : "[AsyncTest] " + ran);
    }

    /**
     * Reports a failed round that was not a timeout: the seed to replay it with, the
     * {@code onTestFailed} event, then the detector reports.
     *
     * <p>Report-only. The {@code failOn} gate ({@link #analyzeAndGate}) intentionally runs only
     * on the success path: a test that already failed does not need a second, synthetic
     * failure from detector findings on top of its own. The caller quiesces the workers first.
     *
     * @param threads     how many workers the round ran, which a replay needs too
     * @param schedule    the schedule of the failed round, which says who ran when in it (#2337), or {@code null} without one
     * @param depth       the controlled schedule's depth, which the seed's line names when it is not the default
     * @param runSeedHint the line about the run's seed, or {@code null} when the round's is enough
     * @return what listeners threw while the reports were delivered, for the caller to attach to
     *         the failure it throws as suppressed, so the run's own failure stays the failure (#1579)
     */
    static List<AssertionError> reportFailure(Throwable failure, long seed, int threads,
                                      @Nullable ControlledSchedule schedule, int depth,
                                      @Nullable String runSeedHint,
                                      Phase2Analysis phase2Analysis) {
        // Surface the seed of the failing round, and say what running it again repeats: on its own
        // only the seed's random choices, under a controlled schedule the interleaving too, unless a
        // worker escaped the schedule.
        System.err.println(replayHint(seed, threads, schedule == null ? null : schedule.summary(), depth));
        printLine(runSeedHint);
        printInterleaving(schedule);
        AsyncTestListenerRegistry.fireTestFailed(failure);
        return printPhase2Reports(phase2Analysis);
    }

    /**
     * The line a failing run prints about its seed. It used to say the seed reproduced the
     * failure, which only a controlled schedule that decided all that ran makes true.
     */
    static String replayHint(long seed, int threads, ControlledSchedule.@Nullable Summary schedule, int depth) {
        String again = "[AsyncTest] Failure with replaySeed=" + seed + "L — "
                + ScheduleGaps.annotation(threads, "replaySeed", seed, schedule != null, depth);
        if (schedule == null) {
            return again + " repeats the seed's random choices, not how the threads interleaved. With controlledSchedule = true"
                    + " a failing round names a seed that repeats both.";
        }
        Unscheduled unscheduled = Unscheduled.NONE.plus(schedule);
        return unscheduled.none() ? again + " replays this interleaving." + ScheduleGaps.unless(unscheduled.stranger())
                : again + " runs the round again, but " + unscheduled.said() + ", so it may interleave differently.";
    }

    /**
     * What a controlled schedule did not decide, in a round or over a run: the seed replays the
     * interleaving only when there was none of it.
     *
     * @param escapes times a worker stopped without reaching a scheduling point
     * @param outside times work of the run was seen on a thread the schedule does not control (#2297, #2308)
     * @param atMonitors how many of the escapes an agent option puts an end to (#2113)
     * @param stranger a thread in woven code that nothing connects to the run, which is not held against the seed (#2321)
     */
    record Unscheduled(long escapes, long outside, long atMonitors, @Nullable String stranger) {

        static final Unscheduled NONE = new Unscheduled(0, 0);

        Unscheduled(long escapes, long outside) {
            this(escapes, outside, 0, null);
        }

        Unscheduled plus(ControlledSchedule.Summary round) {
            return new Unscheduled(escapes + round.escapes(), outside + round.outside(), atMonitors + round.atMonitors(),
                    stranger == null ? round.stranger() : stranger);
        }

        boolean none() {
            return escapes == 0 && outside == 0;
        }

        /** {@return what happened, as part of a sentence} Corpus-eval reads the "N time(s)" of each half. */
        String said() {
            return ScheduleGaps.said(escapes, outside, atMonitors);
        }
    }

    /**
     * The line a run that failed after its first round prints about its run seed: the failing round's
     * own seed does not bring back what the rounds before it left behind (#2108).
     *
     * @param threads how many workers each round ran, which a replay needs too and {@code threadCounts}
     *                changes between runs of one test
     */
    static String failedRunSeedHint(long runSeed, int roundsBefore, int threads, boolean controlled, int depth,
                                    Unscheduled unscheduled) {
        return "[AsyncTest] " + roundsBefore + " round(s) of " + threads + " thread(s) completed before the failure,"
                + " on seeds drawn from runSeed=" + runSeed + "L. If the failure needs what they left behind, "
                + runAgain(threads, runSeed, controlled, depth, unscheduled);
    }

    /** The line a run that timed out prints about its run seed, since no round's seed is printed for it. */
    static String timedOutRunSeedHint(long runSeed, int roundsBefore, int threads, boolean controlled, int depth,
                                      Unscheduled unscheduled) {
        return "[AsyncTest] The run timed out after " + roundsBefore + " completed round(s) of " + threads
                + " thread(s), on seeds drawn from runSeed=" + runSeed + "L. To try for the same timeout, "
                + runAgain(threads, runSeed, controlled, depth, unscheduled);
    }

    /** The line a failed run prints when the test pins {@code runSeed}: the round's own seed cannot join it. */
    static String pinnedRunSeedHint() {
        return "[AsyncTest] This run repeats the runSeed the test sets. To replay the failed round alone, put"
                + " replaySeed in its place; build() refuses both together.";
    }

    /** Corpus-eval reads these lines, and {@code ReplaySeedTapTest} holds it to their shapes. */
    private static String runAgain(int threads, long runSeed, boolean controlled, int depth, Unscheduled unscheduled) {
        return ScheduleGaps.annotation(threads, "runSeed", runSeed, controlled, depth)
                + (controlled ? " replays the run from its first round." : " repeats the random choices of every round.")
                + unscheduledNote(unscheduled);
    }

    /**
     * The line a controlled run prints once its rounds have all completed, for a check made after the
     * run to have a seed to paste (#2106).
     */
    static String completedRunSeedHint(long runSeed, int threads, int depth, Unscheduled unscheduled) {
        return "[AsyncTest] Every round of " + threads + " thread(s) completed under controlledSchedule, on seeds"
                + " drawn from runSeed=" + runSeed + "L. If a check after the run fails, "
                + ScheduleGaps.annotation(threads, "runSeed", runSeed, true, depth) + " replays the run." + unscheduledNote(unscheduled);
    }

    /** {@return what a controlled run whose rounds all passed says about its seed, or {@code null} for nothing} */
    static @Nullable String passedSeedHint(AsyncTestConfig config, boolean drawn, long runSeed, int threads, Unscheduled unscheduled) {
        return drawn ? completedRunSeedHint(runSeed, threads, config.scheduleDepth, unscheduled)
                : passedReplayHint(config.replaySeed, runSeed, unscheduled);
    }

    /**
     * {@return the line for a run on a seed the test pins whose rounds all passed, or {@code null} when every round ran
     * as the seed has it} Without it a pass that did not replay the failure reads as a fixed bug (#2370).
     */
    private static @Nullable String passedReplayHint(long replaySeed, long runSeed, Unscheduled unscheduled) {
        return unscheduled.none() ? null : "[AsyncTest] No round failed on "
                + (replaySeed == 0L ? "runSeed=" + runSeed : "replaySeed=" + replaySeed) + "L, but "
                + unscheduled.said() + ", so the interleaving that failed may not have run again."
                + " Run it once more before taking the failure for fixed.";
    }

    private static String unscheduledNote(Unscheduled unscheduled) {
        return unscheduled.none() ? ScheduleGaps.unless(unscheduled.stranger()) : " Over the run, " + unscheduled.said() + ", so a replay may interleave differently.";
    }

    /**
     * Reports a timeout exactly once — listeners notified, thread dump printed, detector
     * reports flushed — and returns the {@link ConcurrencyRunner.RoundTimeoutError} to throw.
     *
     * <p>Callers that throw the returned error from inside {@link ConcurrencyRunner#execute}'s try block must
     * set {@code timeoutAlreadyReported} first: the returned type satisfies
     * {@link ConcurrencyRunner#isTimeoutLike}, so the enclosing {@code catch (AssertionError)} would
     * otherwise route it through here a second time.
     *
     * <p>The message carries {@link #findingSummary}, which is the only place a timed-out run
     * says whether any detector had an answer: the {@code failOn} gate is success-path-only,
     * so the reports flushed above are all a reader gets, and in a parallel build they are
     * hundreds of interleaved lines from the failure. See {@link #findingSummary}.
     */
    static AssertionError timeoutError(long timeoutMs,
                                               @Nullable Throwable cause,
                                               Phase2Analysis phase2Analysis,
                                               boolean detectDeadlocks,
                                               ConcurrencyRunner.RunProgress progress,
                                               String notes) {
        AsyncTestListenerRegistry.fireTimeout(timeoutMs);
        List<AssertionError> strict;
        // The dump and the findings below it read one JSON thread dump: a cycle that is drawn is the
        // one that is found, and it is read once (#2312).
        try (ThreadDumpSweep ignored = ThreadDumpSweep.open()) {
            if (detectDeadlocks) {
                phase2Analysis.printThreadDump();
                DeadlockDetector.printLearningAndFix();
            }
            // Report-only: this is a failure/timeout path, so the failOn gate in
            // analyzeAndGate (success-path-only) is never reached for this run.
            strict = printPhase2Reports(phase2Analysis);
        }
        AssertionError error = new ConcurrencyRunner.RoundTimeoutError(progress.headline(timeoutMs) + notes
                + findingSummary(phase2Analysis));
        if (cause != null) {
            error.initCause(cause);
        }
        // The timeout is the failure; a listener's error from the reports rides on it (#1579).
        strict.forEach(error::addSuppressed);
        return error;
    }

    /**
     * One sentence naming the detectors that had something to say before the timeout.
     *
     * <p><strong>Why the failure needs this.</strong> {@link #analyzeAndGate} runs on the
     * success path only, so a run that timed out never reaches the {@code failOn} gate and
     * its failure is the timeout, not the finding. The findings are printed to stderr by the
     * caller, but a reader looking at a failing build sees the assertion message first and
     * often only that, and under {@code -T 1C} the reports belong to whichever module happened
     * to be writing at the time. Naming the detectors in the message is what makes "the round
     * timed out" and "here is what was detected" the same sentence.
     *
     * <p>The empty case is reported explicitly rather than omitted. "No enabled detector
     * produced a finding" is a different diagnosis from "a detector fired and you missed it",
     * and silence cannot distinguish them: it is exactly the ambiguity that let 21 example
     * demonstrations name a detector in their {@code @Disabled} reason while failing on a
     * timeout, with nothing to say which of them had a finding waiting (issue #363).
     *
     * <p>Names only, not reports. The reports are already on stderr in full, and an assertion
     * message that inlined them would push the timeout itself off the top of the console.
     */
    private static String findingSummary(Phase2Analysis phase2Analysis) {
        Set<String> named = phase2Analysis.get().keySet();
        if (!phase2Analysis.watched) {
            return " No detector watched these rounds (uninstrumentedRounds).";
        }
        if (named.isEmpty()) {
            return " No enabled detector produced a finding before the timeout.";
        }
        return " " + named.size() + " detector finding(s) recorded before the timeout: "
                + String.join(", ", named) + ". Full reports above.";
    }

    /**
     * The one line a reader sees before a finding's own report: which detector, and how far to
     * trust it.
     *
     * <p>A detectAll run enables every detector, and without this line a recorded deadlock and a
     * pattern the library cannot fully model print identically. A reader who cannot rank findings
     * treats the whole report as noise, so the rank goes first, above the detail.
     *
     * <p>Written to {@code System.err} beside the report rather than prepended to it: the report
     * string is what listeners receive and what tests assert on, and it stays untouched.
     */
    static String trustBanner(String detectorName, TrustTier tier) {
        return "[AsyncTest] " + detectorName + " trust=" + tier + " " + trustHint(tier);
    }

    private static String trustHint(TrustTier tier) {
        return switch (tier) {
            case VERDICT -> "(a finding means the code is wrong; decided from observed state or visible"
                    + " synchronization, and measured on the bug and on its correct twin)";
            case FACT -> "(the report states what was observed or recorded; whether it is a bug is your call)";
            case PROMPT -> "(a prompt to verify; synchronization the library cannot see may make this correct)";
            case ADVISORY -> "(a performance or hygiene note, not a correctness claim)";
        };
    }

    /**
     * Whether this detector's output should fail the run.
     *
     * <p>A detector that graded its findings is judged finding by finding: the run fails when
     * <em>any one</em> of them clears both thresholds. Judging the block as a whole is what made a
     * verdict-grade finding inherit the weakest tier its detector can produce, so a verdict-only
     * gate missed real bugs. Ungraded detectors keep the per-detector answer, which is still right
     * for a detector whose findings are all the same kind.
     */
    private static boolean trips(AsyncTestConfig config, String detectorName, String report,
                                 @Nullable IssueSeverity structuredSeverity,
                                 List<GradedFindings.Grade> grades) {
        if (grades.isEmpty()) {
            return config.failOn.triggeredBy(DetectorDefaultSeverity.of(detectorName, report, structuredSeverity))
                    && DetectorTrust.tierOfDetector(detectorName).atLeast(config.minTrust);
        }
        return grades.stream().anyMatch(grade ->
                config.failOn.triggeredBy(grade.severity()) && grade.tier().atLeast(config.minTrust));
    }

    /**
     * The banner for a detector whose report may grade its findings one by one.
     *
     * <p>The head line claims no more than the weakest finding under it supports: it names the
     * lowest tier, and the span when the grades differ ({@code trust=PROMPT..VERDICT}). It used to
     * name the best tier, so a block holding one observed mutation and one structural note was
     * headed "a finding means the code is wrong", and the note inherited that sentence. Each
     * graded finding then gets a line of its own with its tier and severity, so the reader can
     * tell which line is the verdict. The {@code failOn} gate is unaffected: {@link #trips} still
     * judges every finding on its own grade.
     *
     * <p>An ungraded detector gets the one-line banner of its detector-wide tier.
     */
    static String trustBanner(String detectorName, List<GradedFindings.Grade> grades) {
        if (grades.isEmpty()) {
            return trustBanner(detectorName, DetectorTrust.tierOfDetector(detectorName));
        }
        TrustTier lowest = grades.get(0).tier();
        TrustTier highest = lowest;
        for (GradedFindings.Grade grade : grades) {
            lowest = grade.tier().compareTo(lowest) < 0 ? grade.tier() : lowest;
            highest = grade.tier().compareTo(highest) > 0 ? grade.tier() : highest;
        }
        String span = lowest == highest ? lowest.toString() : lowest + ".." + highest;
        StringBuilder banner = new StringBuilder("[AsyncTest] ").append(detectorName)
                .append(" trust=").append(span).append(' ').append(trustHint(lowest));
        List<String> lines = grades.stream().map(grade -> "finding trust=" + grade.tier()
                + " severity=" + grade.severity() + ": " + grade.summary()).toList();
        for (List<String> same : Boolean.getBoolean(FULL_REPORT_PROPERTY)
                ? lines.stream().map(List::of).toList() : RepeatedLines.alike(lines)) {
            banner.append(System.lineSeparator()).append("[AsyncTest]   ").append(same.get(0));
            if (same.size() > 1) {
                banner.append(System.lineSeparator()).append("[AsyncTest]     ")
                        .append(RepeatedLines.more(same.size() - 1));
            }
        }
        return banner.toString();
    }

    /**
     * Whether a passing run prints this block as one line: when none of its findings is FACT or
     * VERDICT grade. A block holding a verdict among prompts prints in full, so folding never
     * hides a finding the library stands behind.
     */
    static boolean foldsOnConsole(String detectorName, List<GradedFindings.Grade> grades) {
        TrustTier best = grades.stream()
                .map(GradedFindings.Grade::tier)
                .max(java.util.Comparator.naturalOrder())
                .orElseGet(() -> DetectorTrust.tierOfDetector(detectorName));
        return !best.atLeast(TrustTier.FACT);
    }

    /**
     * One line for a folded block: detector, tier, finding count and the first finding's headline.
     *
     * <p>A graded report names its findings in its grades, and a report that keeps structured
     * findings names them in their messages. Only a report with neither, which since #801 is a
     * third-party detector's, is read by its text: one {@code "  - "} bullet per finding, or a
     * single finding headed by its first line. The bullets were the rule for every report until
     * #773, and they also list context and advice, so a folded line could count "Fix" text as
     * findings and lead with it.
     */
    static String foldedLine(String detectorName, String report, List<GradedFindings.Grade> grades,
                             List<String> findingMessages) {
        int count;
        String headline;
        TrustTier tier;
        if (grades.isEmpty() && !findingMessages.isEmpty()) {
            count = findingMessages.size();
            headline = findingMessages.get(0).strip();
            tier = DetectorTrust.tierOfDetector(detectorName);
        } else if (grades.isEmpty()) {
            List<String> bullets = report.lines().filter(l -> l.startsWith("  - ")).toList();
            count = Math.max(1, bullets.size());
            headline = bullets.isEmpty()
                    ? report.lines().map(String::strip).filter(l -> !l.isEmpty()).findFirst().orElse("")
                    : bullets.get(0).substring(4).strip();
            tier = DetectorTrust.tierOfDetector(detectorName);
        } else {
            count = grades.size();
            headline = grades.get(0).summary();
            tier = grades.stream().map(GradedFindings.Grade::tier)
                    .min(java.util.Comparator.naturalOrder()).orElseThrow();
        }
        String finding = headline;
        if (headline.length() > FOLDED_HEADLINE_LIMIT) {
            headline = headline.substring(0, FOLDED_HEADLINE_LIMIT) + "...";
        }
        // Past the limit on purpose: the place is what makes a one-line finding worth opening (#1721).
        headline += siteBelow(report, finding);
        return "[AsyncTest] " + detectorName + " trust=" + tier + " findings=" + count + ": " + headline;
    }

    /** {@return a report as the console shows it: repeated lines once, unless full reports are asked for (#1722)} */
    static String onConsole(String report) {
        return Boolean.getBoolean(FULL_REPORT_PROPERTY) ? report : RepeatedLines.collapse(report);
    }

    /** {@return the line right below {@code finding} in the report, when it says where its object was used} */
    private static String siteBelow(String report, String finding) {
        boolean atFinding = false;
        for (String line : report.lines().map(String::strip).toList()) {
            if (atFinding) {
                return line.startsWith(SiteCapture.REPORT_LINE) ? " [" + line + "]" : "";
            }
            atFinding = line.equals("- " + finding);
        }
        return "";
    }

    /**
     * Prints every finding in full on the failure and timeout paths.
     *
     * <p>Deliberately not folded the way {@link #analyzeAndGate} folds PROMPT and ADVISORY blocks:
     * here the test has already failed on its own evidence, so a prompt-grade finding is no longer
     * noise but a candidate cause, and only failing tests reach this path, which bounds the output.
     *
     * @return what listeners threw while the reports were delivered, which every report still
     *         reached; the caller attaches them to the failure it throws as suppressed (#1579)
     */
    static List<AssertionError> printPhase2Reports(Phase2Analysis phase2Analysis) {
        Map<String, List<GradedFindings.Grade>> graded = phase2Analysis.grades();
        Map<String, IssueSeverity> structured = phase2Analysis.severities();
        List<AssertionError> held;
        Map<String, String> reports = phase2Analysis.get();
        @Nullable List<AssertionError> outer = AsyncTestListenerRegistry.holdListenerAssertions();
        try {
            for (Map.Entry<String, String> finding : reports.entrySet()) {
                List<GradedFindings.Grade> grades = graded.getOrDefault(finding.getKey(), List.of());
                System.err.println("\n" + trustBanner(finding.getKey(), grades));
                System.err.println(onConsole(finding.getValue()));
                AsyncTestListenerRegistry.fireDetectorReport(finding.getKey(), finding.getValue(),
                        structured.get(finding.getKey()), grades);
            }
        } finally {
            // Released in a finally, so a throwing report cannot leave the thread holding.
            held = AsyncTestListenerRegistry.releaseListenerAssertions(outer);
        }
        if (!reports.isEmpty()) {
            announceAgentArguments();
        }
        return held;
    }

    /**
     * Memoizes {@link AsyncTestContext#analyzeAll()} so it runs at most once per
     * {@link ConcurrencyRunner#execute}, no matter how many of the report/gate call sites
     * ({@link #printPhase2Reports}, {@link #timeoutError}, {@link #analyzeAndGate})
     * need the result.
     *
     * <p>{@code analyzeAll} is not guaranteed idempotent for stateful legacy detectors —
     * some accumulate state (deduplicators, violation lists) across calls rather than
     * computing purely from immutable snapshots — so calling it twice in the same run
     * risked double-counting or diverging findings between the two callers. Before this
     * cache existed, the pre-round deadline check in {@link ConcurrencyRunner#execute} could trigger
     * exactly that: it throws via {@link #timeoutError} (one {@code analyzeAll} call),
     * and since the resulting {@link AssertionError}'s message satisfies
     * {@link ConcurrencyRunner#isTimeoutLike}, the surrounding {@code catch (AssertionError e)} block
     * re-wrapped it via a second {@code timeoutError} call — running {@code analyzeAll}
     * a second time for the same test run.
     *
     * <p>Not synchronized: {@link ConcurrencyRunner#execute} only ever calls {@code get()} from the
     * single caller thread, after all worker threads for the current round have
     * finished (see the class Javadoc on {@link AsyncTestContext#analyzeAll()}).
     */
    static final class Phase2Analysis {
        private final AsyncTestContext ctx;
        private final String testName;
        private final boolean watched;
        private @Nullable Map<String, String> reports;
        private @Nullable JfrPinningStream pinningStream;

        Phase2Analysis(AsyncTestContext ctx, String testName) {
            this(ctx, testName, true);
        }

        /** @param watched whether the agent's code was in; if not, the detectors missed what it shows them (#2334) */
        Phase2Analysis(AsyncTestContext ctx, String testName, boolean watched) {
            this.ctx = ctx;
            this.testName = testName;
            this.watched = watched;
        }

        /** Sets the stream {@link #get()} stops before analyzing; {@code null} when there is none. */
        void drainBeforeAnalysis(@Nullable JfrPinningStream stream) {
            this.pinningStream = stream;
        }

        /** Prints the dump of a run that timed out, with a verdict about this run's threads (#2311). */
        void printThreadDump() {
            ctx.printRunThreadDump();
        }

        /**
         * {@return the per-finding grades of this run, keyed by detector}
         *
         * <p>Runs {@link #get()} first: the grades are a by-product of the analysis pass, so
         * reading them before it has run would report the previous pass's, or nothing at all.
         */
        Map<String, List<GradedFindings.Grade>> grades() {
            get();
            return ctx.findingGrades();
        }

        /** {@return the structured severities of this run, keyed by detector; runs {@link #get()} first} */
        Map<String, IssueSeverity> severities() {
            get();
            return ctx.findingSeverities();
        }

        /** {@return the structured finding messages of this run, keyed by detector; runs {@link #get()} first} */
        Map<String, List<String>> messages() {
            get();
            return ctx.findingMessages();
        }

        /** {@return the findings of this run, keyed by the detector that produced each; none for rounds nothing watched} */
        Map<String, String> get() {
            if (!watched) {
                return Map.of();
            }
            Map<String, String> memo = reports;
            if (memo == null) {
                // Last chance for agent-captured accesses still in the ring buffer to reach
                // the detectors. The periodic drain runs every millisecond, so without this the
                // final round could contribute events or not depending on timing. No-op when
                // the registry is not running, i.e. whenever the agent is not attached.
                TelemetryRegistry.flush();
                // JFR delivers pins in batches and had delivered none of them before stop() in
                // the 2026-10-10 probe, so the analysis sees them only after this. Every report
                // path comes through here, the failure and timeout reports included.
                JfrPinningStream pins = pinningStream;
                if (pins != null) {
                    pins.close();
                }
                memo = ctx.analyzeAllNamed();
                reports = memo;
                logNotes(testName, ctx.detectorNotes());
            }
            return memo;
        }
    }

    /**
     * Logs the notes of detectors whose report had no finding, one INFO event per distinct note.
     *
     * <p>Such a report is never printed, so a note in it (a hint that asks the caller to change a
     * recording, such as an undecided {@code SynchronizedNonFinalDetector} slot) reached nobody
     * (#816). A note is not a finding, so it goes to the diagnostic channel at INFO rather than
     * into the report or at WARN. Here, in the memoized analysis, it is said once per run on
     * every path, and at most {@value #NOTE_EVENTS_PER_DETECTOR} times per detector; the
     * {@code notes=} field keeps the total so a reader knows when lines were left out.
     */
    private static void logNotes(String testName, Map<String, List<String>> notes) {
        for (Map.Entry<String, List<String>> e : notes.entrySet()) {
            List<String> lines = e.getValue();
            for (int i = 0; i < Math.min(lines.size(), NOTE_EVENTS_PER_DETECTOR); i++) {
                log.info("runner.detector.note test={} detector={} notes={} note=\"{}\"",
                        testName, e.getKey(), lines.size(), lines.get(i).replace("\"", "\\\""));
            }
        }
    }
}
