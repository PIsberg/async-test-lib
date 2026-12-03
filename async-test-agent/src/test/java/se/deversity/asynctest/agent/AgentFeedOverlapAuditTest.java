package se.deversity.asynctest.agent;

import com.example.agentfixture.FeedAuditSubjects;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.diagnostics.WorkerSlot;
import se.deversity.asynctest.report.Violation;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Which agent-fed detector, if any, already reports the bug a recording-only detector names, on
 * unmodified code that records nothing ({@code docs/analysis/agent-feed-audit.md}).
 *
 * <p>Each row runs a buggy body and its fixed twin on two workers lined up on a barrier, 20 rounds,
 * with every detector on and the agent weaving fields and collections, and pins the detectors that
 * reported. The control row is the README's {@code counter++}, which {@code AtomicityValidator}
 * reports through the agent: without it, a row of silence could mean the harness fed nothing. A row
 * that changes because a detector was moved to the agent feed is the point of the audit; change the
 * pinned set and the write-up together.
 */
@Tag("e2e")
class AgentFeedOverlapAuditTest {

    private static final int THREADS = 2;
    private static final String RUN_FAILED = "<run failed>";
    private static final Map<String, Set<String>> FIRED = new TreeMap<>();

    @BeforeAll
    static void attach() {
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
    static void report() {
        TelemetryRegistry.stop();
        FIRED.forEach((row, detectors) -> System.out.println("AUDIT " + row + " -> " + detectors));
    }

    interface Body {
        void run(int slot) throws Throwable;
    }

    /** Runs {@code body} on two workers lined up on a barrier; returns the detectors that reported. */
    private static Set<String> detectorsReporting(String row, Body body) {
        CyclicBarrier lineUp = new CyclicBarrier(THREADS);
        Set<String> detectors = new TreeSet<>();
        try (AsyncFindings findings = AsyncFindings.collect()) {
            try {
                AsyncTestRunner.run(AsyncTestConfig.builder().threads(THREADS).invocations(20)
                        .detectAll(true).timeoutMs(60_000).licenseMockMode(true).build(), () -> {
                    int slot = WorkerSlot.current();
                    lineUp.await(10, TimeUnit.SECONDS);
                    body.run(slot);
                });
            } catch (Throwable thrown) { // NOPMD - a buggy body may fail its run; the findings are the result
                FIRED.put(row + " (run failed: " + thrown.getClass().getSimpleName() + ")", Set.of());
            }
            for (Violation violation : findings.violations()) {
                detectors.add(violation.detector());
            }
        }
        FIRED.put(row, detectors);
        return detectors;
    }

    private static void assertRow(String row, Set<String> expected, Set<String> actual) {
        assertEquals(expected, actual, row + ": the detectors reporting this body changed. If a detector"
                + " was moved to the agent feed on purpose, update this row and docs/analysis/"
                + "agent-feed-audit.md together; otherwise an agent-fed detector gained or lost a bug class.");
    }

    @Test
    void control_theHarnessFeedsTheAgentPath() {
        FeedAuditSubjects.Counter counter = new FeedAuditSubjects.Counter();
        Set<String> detectors = detectorsReporting("0 CONTROL counter++", slot -> counter.increment());
        assertTrue(detectors.contains("AtomicityValidator"),
                "the README's counter++ was not reported, so the harness is not feeding the agent path"
                        + " and every silent row below means nothing: " + detectors);
    }

    @Test
    void concurrentModification_isReportedAsASharedCollection() {
        FeedAuditSubjects.SharedList buggy = new FeedAuditSubjects.SharedList();
        assertRow("1 CONCURRENT_MODIFICATIONS buggy", Set.of("SharedCollectionDetector"),
                detectorsReporting("1 CONCURRENT_MODIFICATIONS buggy", slot -> {
                    if (slot == 0) {
                        buggy.sum();
                    } else {
                        buggy.add(slot);
                    }
                }));
        FeedAuditSubjects.SharedList fixed = new FeedAuditSubjects.SharedList();
        assertRow("1 CONCURRENT_MODIFICATIONS fixed", Set.of(),
                detectorsReporting("1 CONCURRENT_MODIFICATIONS fixed", slot -> {
                    if (slot == 0) {
                        fixed.sumGuarded();
                    } else {
                        fixed.addGuarded(slot);
                    }
                }));
    }

    @Test
    void visibility_constantFlagIsReported() {
        FeedAuditSubjects.Publication buggy = new FeedAuditSubjects.Publication();
        assertRow("2 VISIBILITY buggy", Set.of("AtomicityValidator"), detectorsReporting("2 VISIBILITY buggy", slot -> {
            if (slot == 0) {
                buggy.publish();
            } else {
                buggy.consume();
            }
        }));
        FeedAuditSubjects.Publication fixed = new FeedAuditSubjects.Publication();
        assertRow("2 VISIBILITY fixed", Set.of(), detectorsReporting("2 VISIBILITY fixed", slot -> {
            if (slot == 0) {
                fixed.publishVolatile();
            } else {
                fixed.consumeVolatile();
            }
        }));
    }

    @Test
    void visibility_staticConstantFlagIsReported() {
        // The same stop flag as row 2, declared static (#1053). A static field's accesses used to
        // share identity 0 with accesses recorded without a receiver, so the rule never judged it.
        assertRow("2c VISIBILITY static flag buggy", Set.of("AtomicityValidator"),
                detectorsReporting("2c VISIBILITY static flag buggy", slot -> {
                    if (slot == 0) {
                        FeedAuditSubjects.StaticStopFlag.stop();
                    } else {
                        FeedAuditSubjects.StaticStopFlag.isStopped();
                    }
                }));
        assertRow("2c VISIBILITY static flag fixed", Set.of(),
                detectorsReporting("2c VISIBILITY static flag fixed", slot -> {
                    if (slot == 0) {
                        FeedAuditSubjects.StaticStopFlag.stopVolatile();
                    } else {
                        FeedAuditSubjects.StaticStopFlag.isStoppedVolatile();
                    }
                }));
    }

    @Test
    void publishingAComputedValue_isAlreadyReported() {
        // The constant-only rows above are excused by AtomicityValidator's rule that a field whose
        // every write stores one constant cannot lose an update. A computed value is not excused,
        // and the unordered write and read are reported: the visibility gap is the constant flag.
        FeedAuditSubjects.Publication publication = new FeedAuditSubjects.Publication();
        java.util.concurrent.atomic.AtomicInteger values = new java.util.concurrent.atomic.AtomicInteger();
        assertRow("2b VISIBILITY computed value buggy", Set.of("AtomicityValidator"),
                detectorsReporting("2b VISIBILITY computed value buggy", slot -> {
                    if (slot == 0) {
                        publication.publishComputed(values.incrementAndGet());
                    } else {
                        publication.consume();
                    }
                }));
    }

    @Test
    void completionLeak_isReportedByCompletableFutureCompletionLeakDetector() {
        assertRow("3 COMPLETABLE_FUTURE_COMPLETION_LEAKS buggy", Set.of("CompletableFutureCompletionLeakDetector"),
                detectorsReporting("3 COMPLETABLE_FUTURE_COMPLETION_LEAKS buggy",
                        slot -> FeedAuditSubjects.awaitBriefly(FeedAuditSubjects.fetchLeaking(slot == 0))));
        assertRow("3 COMPLETABLE_FUTURE_COMPLETION_LEAKS fixed", Set.of(),
                detectorsReporting("3 COMPLETABLE_FUTURE_COMPLETION_LEAKS fixed",
                        slot -> FeedAuditSubjects.awaitBriefly(FeedAuditSubjects.fetchCompleting(slot == 0))));
    }

    @Test
    void aFutureThatLostPutIfAbsent_isNotReported() {
        FeedAuditSubjects.PutIfAbsentCache cache = new FeedAuditSubjects.PutIfAbsentCache();
        assertRow("3b COMPLETABLE_FUTURE_COMPLETION_LEAKS dropped future", Set.of(),
                detectorsReporting("3b COMPLETABLE_FUTURE_COMPLETION_LEAKS dropped future", slot -> cache.load()));
    }

    @Test
    void droppedRejection_isReportedByThreadPoolMonitor() {
        FeedAuditSubjects.Pool pool = new FeedAuditSubjects.Pool();
        Runnable slow = () -> {
            try {
                Thread.sleep(30);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        try {
            assertRow("4 THREAD_POOL buggy", Set.of("ThreadPoolMonitor"), detectorsReporting("4 THREAD_POOL buggy", slot -> {
                for (int i = 0; i < 4; i++) {
                    pool.submitDropping(slow);
                }
            }));
            assertRow("4 THREAD_POOL fixed", Set.of(), detectorsReporting("4 THREAD_POOL fixed", slot -> {
                for (int i = 0; i < 4; i++) {
                    pool.submitCallerRuns(slow);
                }
            }));
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void threadLeak_isReportedByThreadLeakDetector() {
        assertRow("5 THREAD_LEAKS buggy", Set.of("DaemonThreadHygieneDetector", "ThreadLeakDetector"),
                detectorsReporting("5 THREAD_LEAKS buggy", slot -> FeedAuditSubjects.startAndForget()));
        assertRow("5 THREAD_LEAKS fixed", Set.of(),
                detectorsReporting("5 THREAD_LEAKS fixed", slot -> FeedAuditSubjects.startAndJoin()));
    }
}
