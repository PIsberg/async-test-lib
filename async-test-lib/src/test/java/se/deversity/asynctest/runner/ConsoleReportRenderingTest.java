package se.deversity.asynctest.runner;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.testkit.engine.EngineTestKit;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestListener;
import se.deversity.asynctest.AsyncTestListenerRegistry;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.E2E;
import se.deversity.asynctest.telemetry.AttachedAgent;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a passing run prints by default: findings the library stands behind in full, the rest as
 * one line each.
 *
 * <p><strong>Why this exists.</strong> A detectAll run enables every detector with
 * {@code failOn = NONE}, and every PROMPT and ADVISORY block printed its whole report, "Why" and
 * "Fix" text included. The console was dominated by findings the library itself calls a prompt to
 * verify, and the verdicts drowned in them.
 */
@E2E
class ConsoleReportRenderingTest {

    /** Text only the full RecordMutableComponentLeak report contains: its "Fix" advice. */
    private static final String PROMPT_REPORT_BODY = "Copy defensively in a compact constructor";

    private final String agentBefore = TelemetryRegistry.agentArguments();

    @AfterEach
    void clearPropertyAndAgent() {
        System.clearProperty(RunReporter.FULL_REPORT_PROPERTY);
        AttachedAgent.sayItWasAttachedWith(agentBefore);
    }

    @Test
    @DisplayName("a prompt-grade block prints as one line with a pointer to the full text")
    void promptBlockIsFoldedToOneLine() {
        Map<String, String> heard = new ConcurrentHashMap<>();
        String err = run(PromptOnlyDummy.class, heard);

        assertTrue(err.contains("RecordMutableComponentLeakDetector trust=PROMPT findings=1"), err);
        assertTrue(err.contains("-D" + RunReporter.FULL_REPORT_PROPERTY + "=true"),
                "the folded line must say how to see the report in full: " + err);
        assertFalse(err.contains(PROMPT_REPORT_BODY), "the prompt report must not print in full: " + err);
        assertTrue(heard.getOrDefault("RecordMutableComponentLeakDetector", "").contains(PROMPT_REPORT_BODY),
                "listeners still receive the full report text; heard: " + heard.keySet());
    }

    @Test
    @DisplayName("#773: the folded line counts and heads with the report's findings, not its bullets")
    void foldedLineReadsTheStructuredFindings() {
        String err = run(UnboundedQueueDummy.class, new ConcurrentHashMap<>());

        String folded = err.lines().filter(l -> l.contains("UnboundedQueueDetector trust="))
                .findFirst().orElse("");
        // Four body executions create four queues, which the report numbers [1] to [4] and follows
        // with "Fix" advice as bullets. Counting bullets said findings=3 and headed the line with
        // the first piece of advice.
        assertTrue(folded.contains("findings=4: unbounded-queue: Unbounded queue created"), err);
        assertFalse(folded.contains("Use a bounded queue"), "advice is not a finding: " + folded);
    }

    @Test
    @DisplayName("#1721: the folded line says where the first finding's object was used")
    void foldedLineNamesTheLocation() {
        String report = "SHARED COLLECTION ISSUES DETECTED:\n    - java.util.ArrayList\n"
                + "      accessed at: write Cart.add(Cart.java:12); read Cart.get(Cart.java:30)\n"
                + "    - java.util.HashMap\n      accessed at: write Other.put(Other.java:7)\n";
        assertEquals("[AsyncTest] SharedCollectionDetector trust=PROMPT findings=2: java.util.ArrayList "
                        + "[accessed at: write Cart.add(Cart.java:12); read Cart.get(Cart.java:30)]",
                RunReporter.foldedLine("SharedCollectionDetector", report, List.of(),
                        List.of("java.util.ArrayList", "java.util.HashMap")));
        assertFalse(RunReporter.foldedLine("SharedCollectionDetector",
                        "ISSUES:\n    - a\n    - b\n      accessed at: write Other.put(Other.java:7)\n",
                        List.of(), List.of("a", "b")).contains("accessed at"),
                "the second finding's place must not be shown as the first one's");
        assertFalse(RunReporter.foldedLine("SharedCollectionDetector", "ISSUES:\n", List.of(), List.of("x"))
                .contains("["+"accessed"), "a report that names no place prints none");
    }

    @Test
    @DisplayName("a verdict-grade block still prints in full")
    void verdictBlockPrintsInFull() {
        String err = run(VerdictDummy.class, new ConcurrentHashMap<>());

        assertTrue(err.contains("SHARED MESSAGE DIGEST / CRYPTOGRAPHY DETECTED"), err);
    }

    @Test
    @DisplayName("#2047: the first report printed in full is followed by the agent's arguments, once")
    void theAgentArgumentsFollowTheFirstFullReport() {
        RunReporter.AGENT_ARGUMENTS_ANNOUNCED.set(false);
        TelemetryRegistry.agentAttachedWith("fields=true,includes=com.acme");

        String folded = run(PromptOnlyDummy.class, new ConcurrentHashMap<>());
        String passing = run(VerdictDummy.class, new ConcurrentHashMap<>());
        String again = run(VerdictDummy.class, new ConcurrentHashMap<>());
        RunReporter.AGENT_ARGUMENTS_ANNOUNCED.set(false);
        RepeatedThenFailingDummy.BODIES.set(0);
        String failing = run(RepeatedThenFailingDummy.class, new ConcurrentHashMap<>(), 1);

        assertFalse(folded.contains("=fields=true,includes=com.acme"), "a folded line is no report: " + folded);
        assertTrue(passing.indexOf("SHARED MESSAGE DIGEST") >= 0
                && passing.indexOf("SHARED MESSAGE DIGEST") < passing.indexOf("=fields=true,includes=com.acme"), passing);
        assertFalse(again.contains("=fields=true,includes=com.acme"), "once per JVM: " + again);
        assertTrue(failing.contains("=fields=true,includes=com.acme"), "a failing run reports too: " + failing);
    }

    @Test
    @DisplayName("-Dasync-test.report.full=true prints prompt-grade blocks in full again")
    void propertyRestoresFullPrinting() {
        System.setProperty(RunReporter.FULL_REPORT_PROPERTY, "true");
        String err = run(PromptOnlyDummy.class, new ConcurrentHashMap<>());

        assertTrue(err.contains(PROMPT_REPORT_BODY), err);
    }

    @Test
    @DisplayName("#1722: a passing run shows report lines that differ only in numbers once")
    void aPassingRunShowsRepeatedLinesOnce() {
        Map<String, String> heard = new ConcurrentHashMap<>();
        assertRepeatedLinesAreShownOnce(run(RepeatedVerdictDummy.class, heard), heard);
    }

    @Test
    @DisplayName("#1722: so does a run that fails")
    void aFailingRunShowsRepeatedLinesOnce() {
        RepeatedThenFailingDummy.BODIES.set(0);
        Map<String, String> heard = new ConcurrentHashMap<>();
        assertRepeatedLinesAreShownOnce(run(RepeatedThenFailingDummy.class, heard, 1), heard);
    }

    private static void assertRepeatedLinesAreShownOnce(String err, Map<String, String> heard) {
        assertEquals(1, err.lines().filter(l -> l.startsWith("  - Non-atomic 'fill'")).count(), err);
        assertTrue(err.contains("    ... and 3 more like it, different only in numbers"), err);
        String report = heard.getOrDefault("NonAtomicConcurrentMapUpdateDetector", "");
        assertEquals(4, report.lines().filter(l -> l.startsWith("  - Non-atomic 'fill'")).count(),
                "listeners still get every line; heard: " + heard);
    }

    private static String run(Class<?> fixture, Map<String, String> heard) {
        return run(fixture, heard, 0);
    }

    private static String run(Class<?> fixture, Map<String, String> heard, int failed) {
        AsyncTestListener listener = new AsyncTestListener() {
            @Override
            public void onDetectorReport(String detectorName, String report) {
                heard.merge(detectorName, report, String::concat);
            }
        };
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        PrintStream original = System.err;
        AsyncTestListenerRegistry.register(listener);
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            EngineTestKit.engine("junit-jupiter")
                    .selectors(DiscoverySelectors.selectClass(fixture))
                    .execute()
                    .testEvents()
                    .assertStatistics(s -> s.started(1).succeeded(1 - failed).failed(failed));
        } finally {
            System.setErr(original);
            AsyncTestListenerRegistry.unregister(listener);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    /** A record shared by two threads and never written through: a PROMPT-grade finding only. */
    public static class PromptOnlyDummy {
        private final Order order = new Order("A-2", new ArrayList<>(List.of("fixed")));

        @AsyncTest(threads = 2, invocations = 2, licenseMockMode = true,
                   includes = {DetectorType.RECORD_MUTABLE_COMPONENT_LEAK})
        void shareWithoutMutating() {
            AsyncTestContext.recordMutableComponentLeakDetector()
                    .recordShared(order, "order", Thread.currentThread());
        }
    }

    /** A queue created without a bound in every body execution: PROMPT-grade findings, plus advice. */
    public static class UnboundedQueueDummy {
        @AsyncTest(threads = 2, invocations = 2, licenseMockMode = true,
                   includes = {DetectorType.UNBOUNDED_QUEUE})
        void createUnboundedQueue() {
            AsyncTestContext.unboundedQueueDetector().recordQueueCreation(
                    new java.util.concurrent.LinkedBlockingQueue<String>(), "unbounded-queue", -1);
        }
    }

    /** Four maps filled the same wrong way: four findings that differ only in the map. */
    public static class RepeatedVerdictDummy {
        private static final List<ConcurrentHashMap<String, String>> MAPS = List.of(new ConcurrentHashMap<>(),
                new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>());

        @AsyncTest(threads = 2, invocations = 2, licenseMockMode = true,
                   includes = {DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT})
        void fillEachMap() {
            recordFills();
        }

        static void recordFills() {
            MAPS.forEach(map -> AsyncTestContext.nonAtomicConcurrentMapUpdateDetector()
                    .recordCheckThenAct(map, "k", "fill", Thread.currentThread()));
        }
    }

    /** The same findings in a run whose body fails in its second round. */
    public static class RepeatedThenFailingDummy {
        private static final java.util.concurrent.atomic.AtomicInteger BODIES =
                new java.util.concurrent.atomic.AtomicInteger();

        @AsyncTest(threads = 2, invocations = 2, licenseMockMode = true,
                   includes = {DetectorType.CONCURRENT_MAP_CHECK_THEN_ACT})
        void fillEachMapThenFail() {
            RepeatedVerdictDummy.recordFills();
            assertTrue(BODIES.incrementAndGet() <= 2, "fails in the second round");
        }
    }

    /** One MessageDigest used from every worker: a VERDICT-tier detector. */
    public static class VerdictDummy {
        private final MessageDigest shared = sha256();

        @AsyncTest(threads = 2, invocations = 2, licenseMockMode = true,
                   includes = {DetectorType.SHARED_MESSAGE_DIGEST})
        void sharedDigest() {
            AsyncTestContext.sharedMessageDigestDetector()
                    .recordAccess(shared, "shared-sha256", Thread.currentThread());
        }

        private static MessageDigest sha256() {
            try {
                return MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** Shallowly immutable: the list reference is final, the list is not. */
    public record Order(String id, List<String> items) { }
}
