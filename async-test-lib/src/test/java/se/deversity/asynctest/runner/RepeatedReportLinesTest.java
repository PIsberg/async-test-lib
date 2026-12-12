package se.deversity.asynctest.runner;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.DetectorTrust;
import se.deversity.asynctest.diagnostics.GradedFindings;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.NonAtomicConcurrentMapUpdateDetector;
import se.deversity.asynctest.diagnostics.TrustTier;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The console shows report lines that differ only in numbers once, with a count (#1722). */
class RepeatedReportLinesTest {

    @AfterEach
    void clearProperty() {
        System.clearProperty(RunReporter.FULL_REPORT_PROPERTY);
    }

    @Test
    void linesThatDifferOnlyInNumbersAreShownOnceWithACount() {
        assertEquals("""
                RACES:
                  - SlotFixture@1.slot1: thread 67 write followed by thread 64 write
                    ... and 2 more like it, different only in numbers
                  - SlotFixture@1.slot1: thread 67 read followed by thread 64 write
                  - SlotFixture@1.slot2: thread 67 write followed by thread 64 write
                """, RunReporter.onConsole("""
                RACES:
                  - SlotFixture@1.slot1: thread 67 write followed by thread 64 write
                  - SlotFixture@1.slot1: thread 67 read followed by thread 64 write
                  - SlotFixture@2.slot1: thread 74 write followed by thread 72 write
                  - SlotFixture@1.slot2: thread 67 write followed by thread 64 write
                  - SlotFixture@3.slot1: thread 1 write followed by thread 2 write
                """));
    }

    @Test
    void differentPlacesInTheCodeStayApart() {
        String inline = """
                RACES:
                  - Cart.total: written by 2 threads, first at Cart.add(Cart.java:12)
                  - Cart.total: written by 2 threads, first at Cart.add(Cart.java:30)
                """;
        assertEquals(inline, RunReporter.onConsole(inline));
        String below = """
                ISSUES:
                  - StringBuilder@1: mutated by 2 threads
                    accessed at: write Cart.add(Cart.java:12)
                  - StringBuilder@2: mutated by 2 threads
                    accessed at: write Cart.add(Cart.java:30)
                """;
        assertEquals(below, RunReporter.onConsole(below));
    }

    @Test
    void theLinesBelowAFindingGoWithIt() {
        assertEquals("""
                ISSUES:
                  - Map@1: 2 threads
                    accessed at: write Cart.add(Cart.java:12)
                    * thread 4 put
                    ... and 1 more like it, different only in numbers
                  - Map@3: 2 threads
                    * thread 6 removed
                """, RunReporter.onConsole("""
                ISSUES:
                  - Map@1: 2 threads
                    accessed at: write Cart.add(Cart.java:12)
                    * thread 4 put
                  - Map@2: 3 threads
                    accessed at: write Cart.add(Cart.java:12)
                    * thread 5 put
                  - Map@3: 2 threads
                    * thread 6 removed
                """), "a finding whose details differ is another finding");
    }

    @Test
    void sectionsAndPlainTextStayAsTheyAre() {
        String report = """
                First:
                  - Map@1: 2 threads

                Second:
                  - Map@1: 3 threads
                Third:
                  - Map@1: 4 threads
                  Why: line 1
                  Why: line 2

                no newline at the end""";
        assertEquals(report, RunReporter.onConsole(report));
    }

    @Test
    void theFullReportPropertyShowsEveryLine() {
        String report = "RACES:\n  - Map@1: 2 threads\n  - Map@2: 3 threads\n";
        assertTrue(RunReporter.onConsole(report).contains("and 1 more like it"));
        System.setProperty(RunReporter.FULL_REPORT_PROPERTY, "true");
        assertEquals(report, RunReporter.onConsole(report));
    }

    @Test
    void gradeLinesOfTheBannerAreCountedTheSameWay() {
        List<GradedFindings.Grade> grades = new ArrayList<>();
        for (int i = 1; i <= 96; i++) {
            grades.add(grade(TrustTier.VERDICT, "map@" + i + " get-then-put by 2 threads"));
        }
        grades.add(grade(TrustTier.PROMPT, "map@1 get-then-put by 2 threads"));
        String banner = RunReporter.trustBanner("NonAtomicConcurrentMapUpdateDetector", grades);
        assertEquals(4, banner.lines().count(), banner);
        assertTrue(banner.contains("severity=HIGH: map@1 get-then-put by 2 threads"), banner);
        assertTrue(banner.contains("... and 95 more like it, different only in numbers"), banner);
        assertTrue(banner.contains("trust=PROMPT severity=HIGH: map@1"), "another tier is another line: " + banner);

        System.setProperty(RunReporter.FULL_REPORT_PROPERTY, "true");
        String full = RunReporter.trustBanner("NonAtomicConcurrentMapUpdateDetector", grades);
        assertEquals(98, full.lines().count());
        assertFalse(full.contains("more like it"));
    }

    /** The case of the issue: one report per new map, all from the same code. */
    @Test
    void aNewMapPerCallIsOneLine() throws InterruptedException {
        NonAtomicConcurrentMapUpdateDetector detector = new NonAtomicConcurrentMapUpdateDetector();
        List<ConcurrentHashMap<String, Boolean>> maps = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            maps.add(new ConcurrentHashMap<>());
        }
        Thread[] threads = new Thread[2];
        for (int t = 0; t < threads.length; t++) {
            threads[t] = new Thread(() -> maps.forEach(map ->
                    detector.recordCheckThenAct(map, "k", "get-then-put", Thread.currentThread())));
            threads[t].start();
        }
        for (Thread thread : threads) {
            thread.join();
        }
        NonAtomicConcurrentMapUpdateDetector.Report report = detector.analyze();
        assertEquals(12, report.violations.size(), "each map is still a finding of its own");
        String console = RunReporter.onConsole(report.toString());
        assertEquals(1, console.lines().filter(line -> line.contains("Non-atomic 'get-then-put'")).count(), console);
        assertTrue(console.contains("... and 11 more like it"), console);
        assertTrue(console.contains("- Hold one lock"), "the advice stays: " + console);
        String banner = RunReporter.trustBanner("NonAtomicConcurrentMapUpdateDetector", report.grades());
        assertEquals(3, banner.lines().count(), banner);
    }

@Test
    void linesThatListADifferentNumberOfThreadsAreAlike() {
        assertEquals("""
                RACES:
                  - Cart.total: written by (Thread-1, Thread-2) without a lock
                    ... and 2 more like it, different only in numbers
                  - Cart.count: written by (Thread-1, Thread-2) without a lock
                """, RunReporter.onConsole("""
                RACES:
                  - Cart.total: written by (Thread-1, Thread-2) without a lock
                  - Cart.total: written by (Thread-1, Thread-2, Thread-3) without a lock
                  - Cart.total: written by (Thread-4, Thread-5, Thread-6, Thread-7) without a lock
                  - Cart.count: written by (Thread-1, Thread-2) without a lock
                """), "a list of threads is one part, however long (#1794)");
        String named = """
                RACES:
                  - Cart.total: written by (reader, writer)
                  - Cart.total: written by (reader, writer, auditor)
                """;
        assertEquals(named, RunReporter.onConsole(named), "names that differ in more than numbers stay apart");
    }

    @Test
    void numberedFindingsAreCountedLikeDashedOnes() {
        assertEquals("""
                UNBOUNDED QUEUES:
                  [1] LinkedBlockingQueue@1a2b grew to 5000 elements
                    ... and 2 more like it, different only in numbers
                  [4] ArrayDeque@77 grew to 900 elements
                """, RunReporter.onConsole("""
                UNBOUNDED QUEUES:
                  [1] LinkedBlockingQueue@1a2b grew to 5000 elements
                  [2] LinkedBlockingQueue@3c4d grew to 6100 elements
                  [3] LinkedBlockingQueue@5e6f grew to 7000 elements
                  [4] ArrayDeque@77 grew to 900 elements
                """), "UnboundedQueueDetector numbers its findings [1], [2] (#1794)");
    }

    private static GradedFindings.Grade grade(TrustTier tier, String summary) {
        return new GradedFindings.Grade(IssueSeverity.HIGH, tier, summary, DetectorTrust.Evidence.CONTEXTUAL);
    }
}
