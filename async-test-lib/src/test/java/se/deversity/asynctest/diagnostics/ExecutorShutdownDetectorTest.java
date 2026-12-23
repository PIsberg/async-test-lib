package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

public class ExecutorShutdownDetectorTest {

    @Test
    void testNoIssuesWhenNotUsed() {
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        ExecutorShutdownDetector.ExecutorShutdownReport report = detector.analyze();
        assertNotNull(report);
        assertFalse(report.hasIssues());
    }

    @Test
    void testNoIssuesWhenShutdownAndAwaitTermination() throws Exception {
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        ExecutorService ex = Executors.newSingleThreadExecutor();
        detector.recordExecutorCreated(ex, "clean-pool");
        ex.submit(() -> {});
        detector.recordTaskSubmitted(ex);
        ex.shutdown();
        ex.awaitTermination(1, TimeUnit.SECONDS);
        detector.recordShutdownCalled(ex, false);
        detector.recordAwaitTerminationCalled(ex);

        ExecutorShutdownDetector.ExecutorShutdownReport report = detector.analyze();
        assertFalse(report.hasIssues(), "Clean shutdown should report no issues");
        ex.shutdownNow();
    }

    @Test
    void testDetectsExecutorNotShutDown() {
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        ExecutorService ex = Executors.newSingleThreadExecutor();
        detector.recordExecutorCreated(ex, "leaking-pool");
        detector.recordTaskSubmitted(ex);
        // shutdown never called

        ExecutorShutdownDetector.ExecutorShutdownReport report = detector.analyze();
        assertTrue(report.hasIssues(), "Should detect missing shutdown");
        assertFalse(report.notShutDown.isEmpty(), "notShutDown list should contain the entry");
        assertTrue(report.notShutDown.get(0).contains("leaking-pool"));
        ex.shutdownNow();
    }

    @Test
    void testDetectsShutdownWithoutAwaitTermination() {
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        ExecutorService ex = Executors.newSingleThreadExecutor();
        detector.recordExecutorCreated(ex, "no-await-pool");
        detector.recordTaskSubmitted(ex);
        detector.recordShutdownCalled(ex, false);
        // awaitTermination never called

        ExecutorShutdownDetector.ExecutorShutdownReport report = detector.analyze();
        assertTrue(report.hasIssues(), "Should detect missing awaitTermination");
        assertFalse(report.noAwaitTermination.isEmpty());
        assertTrue(report.noAwaitTermination.get(0).contains("no-await-pool"));
        ex.shutdownNow();
    }

    @Test
    void testShutdownWithAwaitTerminationFlagInSingleCall() {
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        ExecutorService ex = Executors.newSingleThreadExecutor();
        detector.recordExecutorCreated(ex, "good-pool");
        detector.recordTaskSubmitted(ex);
        detector.recordShutdownCalled(ex, true); // convenience flag

        ExecutorShutdownDetector.ExecutorShutdownReport report = detector.analyze();
        assertFalse(report.hasIssues(), "Should be clean with convenience flag");
        ex.shutdownNow();
    }

    @Test
    void testAutoNameIsNumbered() {
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        ExecutorService ex = Executors.newCachedThreadPool();
        detector.recordExecutorCreated(ex, null); // no name
        detector.recordTaskSubmitted(ex);

        ExecutorShutdownDetector.ExecutorShutdownReport report = detector.analyze();
        assertTrue(report.hasIssues());
        assertTrue(report.notShutDown.get(0).startsWith("executor@"));
        ex.shutdownNow();
    }

    @Test
    void testNullSafety() {
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        assertDoesNotThrow(() -> {
            detector.recordExecutorCreated(null, "null-pool");
            detector.recordTaskSubmitted(null);
            detector.recordShutdownCalled(null, false);
            detector.recordAwaitTerminationCalled(null);
        });
        assertFalse(detector.analyze().hasIssues());
    }

    @Test
    void testReportToStringContainsFixHint() {
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        ExecutorService ex = Executors.newSingleThreadExecutor();
        detector.recordExecutorCreated(ex, "hint-pool");
        detector.recordTaskSubmitted(ex);

        String str = detector.analyze().toString();
        assertTrue(str.contains("EXECUTOR SHUTDOWN ISSUES DETECTED"));
        assertTrue(str.contains("Fix"));
        ex.shutdownNow();
    }

    @Test
    void testNoIssueWhenNoTasksSubmitted() {
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        ExecutorService ex = Executors.newSingleThreadExecutor();
        detector.recordExecutorCreated(ex, "idle-pool");
        // no tasks submitted, no shutdown — still no issue since no tasks were submitted

        ExecutorShutdownDetector.ExecutorShutdownReport report = detector.analyze();
        assertFalse(report.hasIssues(), "No tasks submitted means no leak risk");
        ex.shutdownNow();
    }

    /**
     * The case #387 is about: an executor this code was handed, not one it created.
     *
     * <p>A shared static pool, an injected dependency and a framework-managed executor all reach
     * the code under test already built, and none of them is its to close. The detector's only
     * ownership signal is {@link ExecutorShutdownDetector#recordExecutorCreated}, so an executor
     * that was never declared has to stay untracked no matter how much traffic it sees. Without
     * this pinned, narrowing the rule by accident or widening it by agent feeding would both look
     * like a passing build.
     */
    @Test
    @DisplayName("an executor that was never declared is not reported, however many tasks it took")
    void anUndeclaredExecutorIsNotThisScopesToClose() {
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        ExecutorService handedToUs = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 25; i++) {
                detector.recordTaskSubmitted(handedToUs);
            }

            ExecutorShutdownDetector.ExecutorShutdownReport report = detector.analyze();

            assertFalse(report.hasIssues(),
                    "not shutting down an executor you were handed is correct, and this detector "
                            + "has no way to know it was handed one except that nobody declared "
                            + "it. Reporting here would report the common correct case: " + report);
        } finally {
            handedToUs.shutdownNow();
        }
    }

    /**
     * The other side of the same contract, pinned so the cost of misusing the API is visible.
     *
     * <p>Declaring an executor this scope did not create makes the detector report correct code.
     * That is not a defect to fix in the detector - nothing in the event stream distinguishes an
     * owned executor from a borrowed one - it is the reason the javadoc says what
     * {@code recordExecutorCreated} means, and the reason this detector is not agent-fed: weaving
     * would declare every executor in the program and produce exactly this finding everywhere.
     */
    @Test
    @DisplayName("declaring an executor you did not create reports correct code, which is the trap")
    void declaringABorrowedExecutorReportsCorrectCode() {
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        ExecutorService handedToUs = Executors.newFixedThreadPool(2);
        try {
            detector.recordExecutorCreated(handedToUs, "borrowed-pool");
            detector.recordTaskSubmitted(handedToUs);

            ExecutorShutdownDetector.ExecutorShutdownReport report = detector.analyze();

            assertTrue(report.hasIssues(),
                    "the declaration is the ownership signal, so declaring a borrowed executor "
                            + "buys the finding. Pinned because it is the cost of the design, not "
                            + "an accident of it");
        } finally {
            handedToUs.shutdownNow();
        }
    }

    @Test
    void aPoolWhoseLastTaskEndsWithinTheGraceIsNotStillRunning() throws Exception {
        // #2080 on CI: a pool shut down in teardown without awaitTermination is not terminated for a
        // moment while its last task and its worker wind down; that moment is not "tasks outlive the test".
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        detector.holdUnclosedUntilTeardown();
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try {
            detector.recordExecutorCreated(ex, "winding-down-pool");
            ex.submit(() -> {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            detector.recordTaskSubmitted(ex);
            detector.analyze();
            ex.shutdown();                   // teardown, without awaitTermination
            ExecutorShutdownDetector.ExecutorShutdownReport afterTeardown = detector.analyzeAfterTeardown();
            assertFalse(afterTeardown.hasIssues(), "the task ended within the grace: " + afterTeardown);
        } finally {
            ex.shutdownNow();
        }
    }

    @Test
    void aSecondTeardownCheckAsksAgainAboutWhatTheFirstReported() throws Exception {
        // #2080: the check after the class's @AfterAll sees only the pools still open then.
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        detector.holdUnclosedUntilTeardown();
        ExecutorService classScoped = Executors.newSingleThreadExecutor();
        ExecutorService leftover = Executors.newSingleThreadExecutor();
        try {
            detector.recordExecutorCreated(classScoped, "class-scoped-pool");
            detector.recordExecutorCreated(leftover, "leftover-pool");
            classScoped.submit(() -> { }).get(5, TimeUnit.SECONDS);
            detector.recordTaskSubmitted(classScoped);
            leftover.submit(() -> { }).get(5, TimeUnit.SECONDS);
            detector.recordTaskSubmitted(leftover);
            detector.analyze();
            assertEquals(2, detector.analyzeAfterTeardown().notShutDown.size(), "both outlive @AfterEach");
            classScoped.shutdown();          // what the class's @AfterAll does
            assertTrue(classScoped.awaitTermination(5, TimeUnit.SECONDS));
            ExecutorShutdownDetector.ExecutorShutdownReport afterAll = detector.analyzeAfterTeardown();
            assertEquals(1, afterAll.notShutDown.size(), afterAll.toString());
            assertTrue(afterAll.notShutDown.get(0).contains("leftover-pool"), afterAll.toString());
        } finally {
            classScoped.shutdownNow();
            leftover.shutdownNow();
        }
    }

    @Test
    void executorShutDownInTeardownWithTasksStillRunningIsReportedByAnalyzeAfterTeardown() throws Exception {
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        detector.holdUnclosedUntilTeardown();
        ExecutorService ex = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch block = new CountDownLatch(1);
        try {
            detector.recordExecutorCreated(ex, "teardown-half-closed");
            ex.submit(() -> {
                started.countDown();
                try {
                    block.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            detector.recordTaskSubmitted(ex);
            assertTrue(started.await(5, TimeUnit.SECONDS));

            // Before @AfterEach runs, analyze() holds back the unclosed executor:
            assertFalse(detector.analyze().hasIssues());

            // In @AfterEach, caller calls shutdown() without awaiting termination while task is still running:
            ex.shutdown();

            ExecutorShutdownDetector.ExecutorShutdownReport afterReport = detector.analyzeAfterTeardown();
            assertTrue(afterReport.hasIssues(),
                    "Executor shut down in @AfterEach whose tasks are still running must be reported: " + afterReport);
            assertFalse(afterReport.stillRunning.isEmpty(), afterReport.toString());
        } finally {
            block.countDown();
            ex.shutdownNow();
        }
    }

    @Test
    void anUnnamedExecutorKeepsOneNumberAndTheNextOneGetsTheNext() {
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        ExecutorService first = Executors.newSingleThreadExecutor();
        ExecutorService second = Executors.newSingleThreadExecutor();
        try {
            detector.recordExecutorCreated(first, null);
            detector.recordExecutorCreated(first, null);
            detector.recordExecutorCreated(second, null);
            detector.recordTaskSubmitted(first);
            detector.recordTaskSubmitted(second);

            ExecutorShutdownDetector.ExecutorShutdownReport report = detector.analyze();
            assertEquals(2, report.notShutDown.size(), "two executors left running: " + report.notShutDown);
            assertTrue(report.notShutDown.stream().anyMatch(line -> line.startsWith("executor@1:")),
                    "the first unnamed executor is executor@1, not its identity hash (#860): " + report.notShutDown);
            assertTrue(report.notShutDown.stream().anyMatch(line -> line.startsWith("executor@2:")),
                    "declaring the first one again did not use up a number: " + report.notShutDown);
        } finally {
            first.shutdownNow();
            second.shutdownNow();
        }
    }

    // #1727: a pool nobody shuts down is easier to fix when the report says where it was made.
    @Test
    @DisplayName("an executor finding says where the executor was created (#1727)")
    void aFindingSaysWhereTheExecutorWasCreated() {
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        ExecutorService ex = Executors.newSingleThreadExecutor();
        try {
            createHere(detector, ex);
            detector.recordTaskSubmitted(ex);

            ExecutorShutdownDetector.ExecutorShutdownReport report = detector.analyze();
            assertTrue(report.toString().contains("    " + SiteCapture.REPORT_LINE
                            + "created ExecutorShutdownDetectorTest.createHere(ExecutorShutdownDetectorTest.java:"),
                    "was:\n" + report);
            assertEquals(java.util.List.of("createHere"), report.structuredViolations.get(0).sites().stream()
                    .map(SiteCapture.Site::methodName).toList());
            assertFalse(report.notShutDown.get(0).contains(SiteCapture.REPORT_LINE),
                    "the finding's own line must not change, or recorded baselines stop matching");
        } finally {
            ex.shutdownNow();
        }
    }

    @Test
    @DisplayName("a closed executor prints no place (#1727)")
    void aClosedExecutorPrintsNoPlace() throws InterruptedException {
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        ExecutorService ex = Executors.newSingleThreadExecutor();
        createHere(detector, ex);
        detector.recordTaskSubmitted(ex);
        ex.shutdown();
        assertTrue(ex.awaitTermination(5, TimeUnit.SECONDS));

        assertFalse(detector.analyze().toString().contains(SiteCapture.REPORT_LINE), "nothing to locate");
    }

    private static void createHere(ExecutorShutdownDetector detector, ExecutorService ex) {
        detector.recordExecutorCreated(ex, "leaking-pool");
    }
}
