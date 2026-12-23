package se.deversity.asynctest.runner;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.DetectorTrust;
import se.deversity.asynctest.diagnostics.ExecutorShutdownDetector;
import se.deversity.asynctest.diagnostics.GradedFindings;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.report.Baseline;
import se.deversity.asynctest.report.Violation;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The prompt made before {@code @AfterAll} is covered by a baseline of the report made after it (#2080).
 *
 * <p>Baseline update mode records only what trips the gate, which is the report after
 * {@code @AfterAll}; an ungraded detector's report is fingerprinted line by line. The prompt is
 * graded so it can carry the PROMPT tier, and fingerprinted by its grades' summaries, so those must
 * be lines of the same report or a baselined finding prints again, as a prompt, on every run.
 */
class DeferredTeardownPromptGradesTest {

    @Test
    @DisplayName("an ungraded detector's prompt fingerprints as lines of its own report")
    void aBaselineOfTheReportAfterAfterAllCoversThePrompt() throws Exception {
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        detector.holdUnclosedUntilTeardown();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            detector.recordExecutorCreated(pool, "class-pool");
            pool.submit(() -> { }).get(5, TimeUnit.SECONDS);
            detector.recordTaskSubmitted(pool);
            detector.analyze();
            ExecutorShutdownDetector.ExecutorShutdownReport report = detector.analyzeAfterTeardown();
            String text = "\n" + report;
            List<String> messages = report.structuredViolations.stream().map(Violation::message).toList();
            Baseline baseline = Baseline.fromSystemProperties();
            List<String> afterAll = baseline.fingerprintsOf(text, List.of());
            List<String> prompt = baseline.fingerprintsOf(text,
                    ConcurrencyRunner.promptGrades(text, null, messages, IssueSeverity.MEDIUM));
            assertFalse(prompt.isEmpty(), text);
            assertTrue(afterAll.containsAll(prompt), "prompt " + prompt + " not among " + afterAll);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("an ungraded detector's judgement before an enclosing @AfterAll fingerprints as lines of its own report (#2086)")
    void aBaselineOfTheFinalReportCoversTheJudgementBeforeAnEnclosingAfterAll() throws Exception {
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        detector.holdUnclosedUntilTeardown();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            detector.recordExecutorCreated(pool, "class-pool");
            pool.submit(() -> { }).get(5, TimeUnit.SECONDS);
            detector.recordTaskSubmitted(pool);
            detector.analyze();
            ExecutorShutdownDetector.ExecutorShutdownReport report = detector.analyzeAfterTeardown();
            String text = "\n" + report;
            List<String> messages = report.structuredViolations.stream().map(Violation::message).toList();
            Baseline baseline = Baseline.fromSystemProperties();
            List<String> afterAll = baseline.fingerprintsOf(text, List.of());
            List<GradedFindings.Grade> staged = ConcurrencyRunner.stageGrades(
                    ConcurrencyRunner.HeldStage.BEFORE_ENCLOSING_AFTER_ALL, "ExecutorShutdownDetector", text, null,
                    messages, IssueSeverity.MEDIUM);
            // As judgeHeld reports it: the note appended, graded as stageGrades says.
            String noted = text + "\n" + ConcurrencyRunner.ENCLOSING_AFTER_ALL_FOLLOWS;
            List<String> between = baseline.fingerprintsOf(noted, staged == null ? List.of() : staged);
            assertFalse(between.isEmpty(), noted);
            assertTrue(afterAll.containsAll(between), "the judgement between the two @AfterAll methods "
                    + between + " is not among the final report's " + afterAll + ", so a baseline never covers it");
            assertTrue(staged != null && staged.stream().allMatch(
                            g -> g.tier() == DetectorTrust.tierOfDetector("ExecutorShutdownDetector")),
                    "it stays at the detector's own tier, as an enclosing @AfterAll that asserts on it expects: " + staged);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("a message that goes on to name its site is matched by its first line")
    void aMultiLineMessageIsCoveredToo() {
        // DaemonThreadHygieneDetector's shape when it captured a creation site; whether it captures one
        // depends on the stack the test runs on (Gradle's worker gives none), so the shape is built here.
        String first = "'class-worker' (thread name='class-worker', id=27) is non-daemon and still alive after"
                + " the test's teardown";
        String site = "    First recorded at: com.example.Fixture.start(Fixture.java:12)";
        String message = first + "\n" + site;
        String text = "\nDaemonThreadHygieneReport:\n  - " + message + "\n";
        Baseline baseline = Baseline.fromSystemProperties();
        List<String> afterAll = baseline.fingerprintsOf(text, List.of());
        List<String> prompt = baseline.fingerprintsOf(text,
                ConcurrencyRunner.promptGrades(text, null, List.of(message), IssueSeverity.MEDIUM));
        assertTrue(prompt.size() == 1 && afterAll.containsAll(prompt), "prompt " + prompt + " not among " + afterAll);
    }

    @Test
    @DisplayName("of two findings whose names end alike, each is matched to its own line")
    void twoFindingsWhoseNamesEndAlikeKeepTheirOwnLines() {
        String report = "\nEXECUTOR SHUTDOWN ISSUES DETECTED:\n  - io-pool: 1 task(s) submitted\n  - pool: 1 task(s) submitted\n";
        List<String> summaries = ConcurrencyRunner.promptGrades(report, null,
                List.of("pool: 1 task(s) submitted", "io-pool: 1 task(s) submitted"), IssueSeverity.MEDIUM)
                .stream().map(g -> g.summary()).toList();
        assertTrue(summaries.equals(List.of("- pool: 1 task(s) submitted", "- io-pool: 1 task(s) submitted")),
                "each message keeps its own line: " + summaries);
    }
}
