package se.deversity.asynctest.runner;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.ExecutorShutdownDetector;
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
}
