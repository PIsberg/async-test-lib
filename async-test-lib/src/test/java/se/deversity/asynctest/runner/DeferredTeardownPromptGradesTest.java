package se.deversity.asynctest.runner;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.DaemonThreadHygieneDetector;
import se.deversity.asynctest.diagnostics.ExecutorShutdownDetector;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.report.Baseline;
import se.deversity.asynctest.report.Violation;

import java.util.List;
import java.util.concurrent.CountDownLatch;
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
    @DisplayName("a message that goes on to name its site is matched by its first line")
    void aMultiLineMessageIsCoveredToo() throws Exception {
        DaemonThreadHygieneDetector detector = new DaemonThreadHygieneDetector();
        detector.holdAliveUntilTeardown();
        CountDownLatch release = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "class-worker");
        worker.setDaemon(false);
        try {
            detector.recordThread(worker, "class-worker");
            worker.start();
            detector.analyze();
            DaemonThreadHygieneDetector.Report report = detector.analyzeAfterTeardown();
            String text = "\n" + report;
            List<String> messages = report.structuredViolations.stream().map(Violation::message).toList();
            assertTrue(messages.size() == 1 && messages.get(0).lines().count() > 1,
                    "the case under test is a message with its site on a second line: " + messages);
            Baseline baseline = Baseline.fromSystemProperties();
            List<String> afterAll = baseline.fingerprintsOf(text, List.of());
            List<String> prompt = baseline.fingerprintsOf(text,
                    ConcurrencyRunner.promptGrades(text, null, messages, IssueSeverity.MEDIUM));
            assertTrue(afterAll.containsAll(prompt), "prompt " + prompt + " not among " + afterAll);
        } finally {
            release.countDown();
            worker.join(5_000);
        }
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
