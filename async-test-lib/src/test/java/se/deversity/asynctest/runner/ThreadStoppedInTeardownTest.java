package se.deversity.asynctest.runner;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.ClassTemplate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ClassTemplateInvocationContext;
import org.junit.jupiter.api.extension.ClassTemplateInvocationContextProvider;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.platform.testkit.engine.EngineTestKit;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestListener;
import se.deversity.asynctest.AsyncTestListenerRegistry;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.E2E;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.report.StrictModeListener;
import se.deversity.asynctest.report.Violation;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * A thread the body starts and the test class stops in {@code @AfterEach} is not leaked (#1576).
 *
 * <p>Analysis runs inside the test method, before JUnit calls {@code @AfterEach}, so a worker of a
 * fixture-owned pool that teardown stops read as "started but never terminated (still alive)", a
 * VERDICT at HIGH that failed the test under {@code failOn = HIGH}. The still-alive verdict now waits
 * for the test instance's {@code @AfterEach} methods, as an executor's "never shut down" does
 * (#996), and is reported then if the thread is still alive. The body records its thread as the
 * agent's woven {@code Thread.start} would, so the agent is not needed here.
 *
 * <p>A class that declares {@code @AfterAll} may stop the thread there, as a class-scoped server or
 * client does, so what is alive after {@code @AfterEach} is reported as a prompt and judged, and
 * gated, again once the class has finished (#2080). The fixtures that pin a real leak therefore
 * release their workers from the outer test, after the run, not in an {@code @AfterAll} of their own.
 */
@E2E
class ThreadStoppedInTeardownTest {

    private static final String DETECTOR = "ThreadLeakDetector";
    private static final Map<String, String> REPORTS = new ConcurrentHashMap<>();
    private static final List<Violation> VIOLATIONS = new CopyOnWriteArrayList<>();

    /** Starts a worker that waits for {@code stop}, and records it as the agent would. */
    static Thread startWorker(CountDownLatch stop, String name) {
        Thread worker = new Thread(() -> {
            try {
                stop.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, name);
        worker.setDaemon(true);
        AsyncTestContext.threadLeakDetector().recordThreadStart(worker, name);
        worker.start();
        return worker;
    }

    /** Starts a worker in the body and stops it in {@code @AfterEach}. */
    public static class StoppedInAfterEach {
        private final CountDownLatch stop = new CountDownLatch(1);
        private final List<Thread> workers = new CopyOnWriteArrayList<>();

        @AsyncTest(threads = 2, invocations = 3, includes = DetectorType.THREAD_LEAKS, failOn = FailOn.HIGH)
        void body() {
            workers.add(startWorker(stop, "fixture-worker"));
        }

        @AfterEach
        void stopTheWorkers() throws InterruptedException {
            stop.countDown();
            for (Thread worker : workers) {
                worker.join(2_000);
            }
        }
    }

    /** Starts a worker in the body that its {@code @AfterEach} leaves running. */
    public static class NeverStopped {
        static volatile CountDownLatch STOP = new CountDownLatch(1);

        @BeforeAll
        static void arm() {
            STOP = new CountDownLatch(1);
        }

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.THREAD_LEAKS)
        void body() {
            startWorker(STOP, "forgotten-worker");
        }

        @AfterEach
        void stopNothing() {
            // A teardown that forgets the worker.
        }
    }

    /** {@link NeverStopped} with a gate the finding's HIGH severity reaches. */
    public static class NeverStoppedUnderAGate {
        static volatile CountDownLatch STOP = new CountDownLatch(1);

        @BeforeAll
        static void arm() {
            STOP = new CountDownLatch(1);
        }

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.THREAD_LEAKS, failOn = FailOn.HIGH)
        void body() {
            startWorker(STOP, "forgotten-worker");
        }

        @AfterEach
        void stopNothing() {
            // A teardown that forgets the worker, so the gate applies after it.
        }
    }

    /** Starts a worker in the body of a class-scoped fixture that {@code @AfterAll} stops (#2080). */
    public static class StoppedInAfterAll {
        static volatile CountDownLatch STOP = new CountDownLatch(1);
        static final List<Thread> WORKERS = new CopyOnWriteArrayList<>();

        @BeforeAll
        static void arm() {
            STOP = new CountDownLatch(1);
            WORKERS.clear();
        }

        @AsyncTest(threads = 2, invocations = 3, includes = DetectorType.THREAD_LEAKS, failOn = FailOn.HIGH)
        void body() {
            WORKERS.add(startWorker(STOP, "class-fixture-worker"));
        }

        @AfterAll
        static void stopTheWorkers() throws InterruptedException {
            STOP.countDown();
            for (Thread worker : WORKERS) {
                worker.join(2_000);
            }
        }
    }

    /** The fixture belongs to the enclosing class, whose {@code @AfterAll} stops it; the {@code @Nested} class has none (#2080). */
    public static class OuterStopsInAfterAll {
        static volatile CountDownLatch STOP = new CountDownLatch(1);
        static final List<Thread> WORKERS = new CopyOnWriteArrayList<>();

        @BeforeAll
        static void arm() {
            STOP = new CountDownLatch(1);
            WORKERS.clear();
        }

        @AfterAll
        static void stopTheWorkers() throws InterruptedException {
            STOP.countDown();
            for (Thread worker : WORKERS) {
                worker.join(2_000);
            }
        }

        @Nested
        class Inner {
            @AsyncTest(threads = 2, invocations = 1, includes = DetectorType.THREAD_LEAKS, failOn = FailOn.HIGH)
            void body() {
                WORKERS.add(startWorker(STOP, "outer-fixture-worker"));
            }
        }
    }

    /**
     * {@link OuterStopsInAfterAll} with an {@code @AfterAll} on the {@code @Nested} class too, which
     * stops nothing: the enclosing one still stops the fixture after it (#2086).
     */
    public static class OuterStopsPastANestedAfterAll {
        static volatile CountDownLatch STOP = new CountDownLatch(1);
        static final List<Thread> WORKERS = new CopyOnWriteArrayList<>();

        @BeforeAll
        static void arm() {
            STOP = new CountDownLatch(1);
            WORKERS.clear();
        }

        @AfterAll
        static void stopTheWorkers() throws InterruptedException {
            STOP.countDown();
            for (Thread worker : WORKERS) {
                worker.join(2_000);
            }
        }

        @Nested
        class Inner {
            @AsyncTest(threads = 2, invocations = 1, includes = DetectorType.THREAD_LEAKS, failOn = FailOn.HIGH)
            void body() {
                WORKERS.add(startWorker(STOP, "outer-fixture-worker"));
            }

            @AfterAll
            static void closeSomethingElse() {
                // The nested class's own teardown, which does not own the fixture.
            }
        }
    }

    /** Both classes declare {@code @AfterAll} and neither stops the body's worker (#2086). */
    public static class NeitherAfterAllStops {
        static volatile CountDownLatch STOP = new CountDownLatch(1);

        @BeforeAll
        static void arm() {
            STOP = new CountDownLatch(1);
        }

        @AfterAll
        static void closeSomethingElse() {
            // The enclosing class's teardown, which forgets the worker.
        }

        @Nested
        class Inner {
            @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.THREAD_LEAKS, failOn = FailOn.HIGH)
            void body() {
                startWorker(STOP, "unowned-worker");
            }

            @AfterAll
            static void closeSomethingElseToo() {
                // The nested class's teardown, which forgets it too.
            }
        }
    }

    /** Two invocations of a class template; its {@code @AfterAll} runs after both invocations' contexts close. */
    static final class OneInvocation implements ClassTemplateInvocationContextProvider {
        @Override
        public boolean supportsClassTemplate(ExtensionContext context) {
            return true;
        }

        @Override
        public Stream<ClassTemplateInvocationContext> provideClassTemplateInvocationContexts(ExtensionContext context) {
            return Stream.of(new ClassTemplateInvocationContext() { }, new ClassTemplateInvocationContext() { });
        }
    }

    /** A class template (the shape of {@code @ParameterizedClass}) whose {@code @AfterAll} stops the fixture (#2080). */
    @ClassTemplate
    @ExtendWith(OneInvocation.class)
    public static class TemplateStopsInAfterAll {
        static volatile CountDownLatch STOP = new CountDownLatch(1);
        static final List<Thread> WORKERS = new CopyOnWriteArrayList<>();

        @BeforeAll
        static void arm() {
            STOP = new CountDownLatch(1);
            WORKERS.clear();
        }

        @AsyncTest(threads = 2, invocations = 1, includes = DetectorType.THREAD_LEAKS, failOn = FailOn.HIGH)
        void body() {
            WORKERS.add(startWorker(STOP, "template-fixture-worker"));
        }

        @AfterAll
        static void stopTheWorkers() throws InterruptedException {
            STOP.countDown();
            for (Thread worker : WORKERS) {
                worker.join(2_000);
            }
        }
    }

    /** Leaves its worker running past an {@code @AfterAll}, with no gate: only a strict listener fails it (#2080). */
    public static class NeverStoppedUngated {
        static volatile CountDownLatch STOP = new CountDownLatch(1);

        @BeforeAll
        static void arm() {
            STOP = new CountDownLatch(1);
        }

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.THREAD_LEAKS, failOn = FailOn.NONE)
        void body() {
            startWorker(STOP, "ungated-class-worker");
        }

        @AfterAll
        static void closeSomethingElse() {
            // A class teardown that forgets the worker.
        }
    }

    /** Registers a strict listener for the class and unregisters it in {@code @AfterAll}, leaving its worker running. */
    public static class StrictUntilAfterAll {
        static volatile CountDownLatch STOP = new CountDownLatch(1);
        static volatile AsyncTestListenerRegistry.Registration strict;

        @BeforeAll
        static void arm() {
            STOP = new CountDownLatch(1);
            strict = AsyncTestListenerRegistry.registerScoped(new StrictModeListener());
        }

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.THREAD_LEAKS, failOn = FailOn.NONE)
        void body() {
            startWorker(STOP, "strict-class-worker");
        }

        @AfterAll
        static void unregister() {
            strict.close();
        }
    }

    /**
     * The nested class stops its own fixture in its {@code @AfterAll}; the enclosing class's
     * {@code @AfterAll} reads what was reported by then (the consumer shape, #2080).
     */
    public static class NestedStopsItsOwn {
        static volatile CountDownLatch STOP = new CountDownLatch(1);
        static final CountDownLatch LEFTOVER = new CountDownLatch(1);
        static final List<Violation> SEEN_BY_THE_ENCLOSING_AFTER_ALL = new CopyOnWriteArrayList<>();

        @BeforeAll
        static void arm() {
            STOP = new CountDownLatch(1);
            SEEN_BY_THE_ENCLOSING_AFTER_ALL.clear();
        }

        @AfterAll
        static void readTheReports() {
            SEEN_BY_THE_ENCLOSING_AFTER_ALL.addAll(VIOLATIONS);
        }

        @Nested
        class Inner {
            @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.THREAD_LEAKS, failOn = FailOn.NONE)
            void body() {
                startWorker(STOP, "nested-fixture-worker");
                startWorker(LEFTOVER, "nested-leftover-worker");
            }

            @AfterAll
            static void stopTheFixture() throws InterruptedException {
                STOP.countDown();
                Thread.sleep(50);
            }
        }
    }

    /** Has an {@code @AfterAll}, but it leaves the body's worker running (#2080). */
    public static class NeverStoppedDespiteAnAfterAll {
        static volatile CountDownLatch STOP = new CountDownLatch(1);

        @BeforeAll
        static void arm() {
            STOP = new CountDownLatch(1);
        }

        @AsyncTest(threads = 1, invocations = 1, includes = DetectorType.THREAD_LEAKS, failOn = FailOn.HIGH)
        void body() {
            startWorker(STOP, "forgotten-class-worker");
        }

        @AfterAll
        static void closeSomethingElse() {
            // A class teardown that forgets the worker.
        }
    }

    @Test
    @DisplayName("a thread stopped in @AfterEach is not reported, and does not fail failOn = HIGH")
    void stoppedInAfterEachIsSilent() {
        var results = run(StoppedInAfterEach.class);
        assertFalse(REPORTS.containsKey(DETECTOR),
                "the test class stopped its workers in @AfterEach, which JUnit runs after the test "
                        + "method and so after analysis. Report: " + REPORTS.get(DETECTOR));
        assertEquals(0, results.failed().count(), "a correct teardown failed the test: " + results.list());
    }

    @Test
    @DisplayName("a thread still alive after @AfterEach is reported")
    void neverStoppedIsReported() {
        try {
            run(NeverStopped.class);
        } finally {
            NeverStopped.STOP.countDown();
        }
        String report = REPORTS.get(DETECTOR);
        assertTrue(report != null && report.contains("forgotten-worker"),
                "nothing stopped the worker, so it outlives the test. Reports: " + REPORTS);
    }

    @Test
    @DisplayName("a held leak still fails the test at failOn once teardown has not stopped the thread")
    void theHeldLeakIsGated() {
        org.junit.platform.testkit.engine.Events results;
        try {
            results = run(NeverStoppedUnderAGate.class);
        } finally {
            NeverStoppedUnderAGate.STOP.countDown();
        }
        assertEquals(1, results.failed().count(),
                "the run passed its own gate before teardown, so the leak held past @AfterEach must "
                        + "apply failOn = HIGH itself: " + results.list());
        Throwable failure = results.failed().stream().findFirst()
                .flatMap(e -> e.getPayload(org.junit.platform.engine.TestExecutionResult.class))
                .flatMap(org.junit.platform.engine.TestExecutionResult::getThrowable).orElseThrow();
        assertTrue(failure.getMessage().contains("at or above failOn")
                && failure.getMessage().contains(DETECTOR), failure.getMessage());
    }

    @Test
    @DisplayName("a thread a class-scoped fixture stops in @AfterAll is not reported, and fails nothing (#2080)")
    void stoppedInAfterAllIsSilent() {
        var results = runAll(StoppedInAfterAll.class);
        assertOnlyPrompts("the class stopped its workers in @AfterAll");
        assertEquals(0, results.failed().count(), "a correct class teardown failed: " + results.list());
    }

    @Test
    @DisplayName("a thread the enclosing class's @AfterAll stops is a prompt for a @Nested test, not a failure (#2080)")
    void stoppedInTheEnclosingAfterAllIsSilent() {
        var results = runAll(OuterStopsInAfterAll.class);
        assertOnlyPrompts("the enclosing class stopped the workers in @AfterAll");
        assertEquals(0, results.failed().count(), "a correct enclosing teardown failed: " + results.list());
    }

    @Test
    @DisplayName("a thread the enclosing @AfterAll stops is not gated when the @Nested class declares @AfterAll too (#2086)")
    void stoppedInTheEnclosingAfterAllPastANestedOneIsNotGated() {
        var results = runAll(OuterStopsPastANestedAfterAll.class);
        assertEquals(0, results.failed().count(),
                "the enclosing @AfterAll stopped the workers after the nested one ran: " + results.list());
        List<Violation> judgedAfterEverything = VIOLATIONS.stream()
                .filter(v -> DETECTOR.equals(v.detector()) && !isPrompt(v) && !beforeAnEnclosingAfterAll(v)).toList();
        assertEquals(List.of(), judgedAfterEverything,
                "after the enclosing @AfterAll nothing is alive, so nothing is judged then");
    }

    @Test
    @DisplayName("strict mode does not fail between a nested and an enclosing @AfterAll (#2086)")
    void strictModeWaitsForTheOutermostAfterAll() {
        org.junit.platform.testkit.engine.Events stopped;
        org.junit.platform.testkit.engine.Events leaked;
        try (AsyncTestListenerRegistry.Registration s = AsyncTestListenerRegistry.registerScoped(new StrictModeListener())) {
            stopped = runAll(OuterStopsPastANestedAfterAll.class);
            try {
                leaked = runAll(NeitherAfterAllStops.class);
            } finally {
                NeitherAfterAllStops.STOP.countDown();
            }
        }
        assertEquals(0, stopped.failed().count(),
                "strict mode failed on a judgement the enclosing @AfterAll made wrong: " + stopped.list());
        assertEquals(1, leaked.failed().count(), "strict mode must fail once on the leak no @AfterAll stopped: " + leaked.list());
    }

    @Test
    @DisplayName("a thread no @AfterAll stops fails the outermost class that declares one (#2086)")
    void neitherAfterAllStoppingFailsTheOutermostClass() {
        org.junit.platform.testkit.engine.Events events;
        try {
            events = runAll(NeitherAfterAllStops.class);
        } finally {
            NeitherAfterAllStops.STOP.countDown();
        }
        assertEquals(1, events.failed().count(), "the leak must fail one class at failOn = HIGH: " + events.list());
        org.junit.platform.engine.TestDescriptor failed = events.failed().stream().findFirst().orElseThrow().getTestDescriptor();
        assertTrue(failed.getUniqueId().toString().endsWith("NeitherAfterAllStops]"),
                "the gate waits for the outermost @AfterAll, so the enclosing class fails, not the nested one: " + failed);
        assertTrue(VIOLATIONS.stream().anyMatch(v -> DETECTOR.equals(v.detector()) && beforeAnEnclosingAfterAll(v)
                        && String.valueOf(v).contains("unowned-worker")),
                "between the two @AfterAll methods the leak is reported at the detector's tier, ungated: " + VIOLATIONS);
    }

    @Test
    @DisplayName("a class template's @AfterAll, which runs after its invocation closes, is waited for (#2080)")
    void stoppedInAClassTemplateAfterAllIsSilent() {
        var results = runAll(TemplateStopsInAfterAll.class);
        assertOnlyPrompts("the class template stopped its workers in @AfterAll");
        assertEquals(0, results.failed().count(), "a correct template teardown failed: " + results.list());
    }

    @Test
    @DisplayName("strict mode does not fail on the prompt; it fails on what @AfterAll leaves running (#2080)")
    void strictModeWaitsForAfterAll() {
        org.junit.platform.testkit.engine.Events stopped;
        org.junit.platform.testkit.engine.Events leaked;
        try (AsyncTestListenerRegistry.Registration s = AsyncTestListenerRegistry.registerScoped(new StrictModeListener())) {
            stopped = runAll(StoppedInAfterAll.class);
            try {
                leaked = runAll(NeverStoppedDespiteAnAfterAll.class);
            } finally {
                NeverStoppedDespiteAnAfterAll.STOP.countDown();
            }
        }
        assertEquals(0, stopped.failed().count(), "strict mode failed on a prompt @AfterAll made wrong: " + stopped.list());
        assertEquals(1, leaked.failed().count(), "strict mode must fail on the leak @AfterAll left: " + leaked.list());
    }

    @Test
    @DisplayName("with no gate, strict mode alone fails the class on what @AfterAll leaves running (#2080)")
    void strictModeAloneFailsTheLeak() {
        org.junit.platform.testkit.engine.Events leaked;
        try (AsyncTestListenerRegistry.Registration s = AsyncTestListenerRegistry.registerScoped(new StrictModeListener())) {
            leaked = runAll(NeverStoppedUngated.class);
        } finally {
            NeverStoppedUngated.STOP.countDown();
        }
        assertStrictFailure(leaked);
    }

    @Test
    @DisplayName("a strict listener the class unregisters in @AfterAll still fails it on the leak (#2080)")
    void aStrictListenerGoneByTheJudgementStillFailsTheLeak() {
        org.junit.platform.testkit.engine.Events leaked;
        try {
            leaked = runAll(StrictUntilAfterAll.class);
        } finally {
            StrictUntilAfterAll.STOP.countDown();
        }
        assertStrictFailure(leaked);
    }

    @Test
    @DisplayName("a @Nested class's own @AfterAll is waited for, before the enclosing one runs (#2080)")
    void aNestedClassIsJudgedBeforeTheEnclosingAfterAll() {
        try {
            runAll(NestedStopsItsOwn.class);
        } finally {
            NestedStopsItsOwn.LEFTOVER.countDown();
        }
        List<String> verdicts = NestedStopsItsOwn.SEEN_BY_THE_ENCLOSING_AFTER_ALL.stream()
                .filter(v -> DETECTOR.equals(v.detector())
                        && !String.valueOf(v.attributes().get("report")).contains(ConcurrencyRunner.AFTER_ALL_MAY_STOP))
                .map(String::valueOf).toList();
        assertTrue(verdicts.stream().anyMatch(v -> v.contains("nested-leftover-worker")),
                "the enclosing @AfterAll must see the leftover judged at the detector's tier: " + verdicts);
        assertTrue(verdicts.stream().noneMatch(v -> v.contains("nested-fixture-worker")),
                "the nested @AfterAll stopped the fixture, so it is never more than a prompt: " + verdicts);
    }

    /**
     * Whether a finding is the prompt made before {@code @AfterAll}: every finding graded PROMPT, and
     * the note. The detector's own tier is PROMPT on both reports, so it cannot tell them apart.
     */
    private static boolean isPrompt(Violation v) {
        return String.valueOf(v.attributes().get("report")).contains(ConcurrencyRunner.AFTER_ALL_MAY_STOP)
                && String.valueOf(v.attributes().get("findingTiers")).matches("PROMPT(,PROMPT)*");
    }

    /** Whether a finding is the judgement made between a {@code @Nested} class's {@code @AfterAll} and an enclosing one (#2086). */
    private static boolean beforeAnEnclosingAfterAll(Violation v) {
        return String.valueOf(v.attributes().get("report")).contains(ConcurrencyRunner.ENCLOSING_AFTER_ALL_FOLLOWS);
    }

    /** The class failed once, on the strict listener's error, not on a gate. */
    private static void assertStrictFailure(org.junit.platform.testkit.engine.Events events) {
        assertEquals(1, events.failed().count(), "strict mode must fail on the leak @AfterAll left: " + events.list());
        Throwable failure = events.failed().stream().findFirst()
                .flatMap(e -> e.getPayload(org.junit.platform.engine.TestExecutionResult.class))
                .flatMap(org.junit.platform.engine.TestExecutionResult::getThrowable).orElseThrow();
        assertTrue(String.valueOf(failure.getMessage()).contains("[async-test strict mode]"),
                "the failure is the strict listener's: " + failure);
    }

    @Test
    @DisplayName("a thread still alive after @AfterAll is reported, and fails the class at failOn (#2080)")
    void neverStoppedDespiteAnAfterAllIsReportedAndGated() {
        org.junit.platform.testkit.engine.Events results;
        try {
            results = runAll(NeverStoppedDespiteAnAfterAll.class);
        } finally {
            NeverStoppedDespiteAnAfterAll.STOP.countDown();
        }
        String report = REPORTS.get(DETECTOR);
        assertTrue(report != null && report.contains("forgotten-class-worker")
                        && !report.contains(ConcurrencyRunner.AFTER_ALL_MAY_STOP),
                "nothing stopped the worker, so it is judged again after the class. Reports: " + REPORTS);
        assertEquals(1, results.failed().count(), "the leak must apply failOn = HIGH once the class has"
                + " finished: " + results.list());
        assertTrue(results.failed().stream().allMatch(e -> e.getTestDescriptor().isContainer()),
                "the judgement after @AfterAll fails the class, not the test, which had passed: " + results.list());
        assertTrue(VIOLATIONS.stream().anyMatch(ThreadStoppedInTeardownTest::isPrompt),
                "before @AfterAll the same thread was a prompt: " + VIOLATIONS);
        Throwable failure = results.failed().stream().findFirst()
                .flatMap(e -> e.getPayload(org.junit.platform.engine.TestExecutionResult.class))
                .flatMap(org.junit.platform.engine.TestExecutionResult::getThrowable).orElseThrow();
        assertTrue(failure.getMessage().contains("at or above failOn")
                && failure.getMessage().contains(DETECTOR), failure.getMessage());
    }

    private static org.junit.platform.testkit.engine.Events run(Class<?> fixture) {
        return capture(fixture).testEvents();
    }

    /** Test and container events: a verdict held until the class finishes fails the class. */
    private static org.junit.platform.testkit.engine.Events runAll(Class<?> fixture) {
        return capture(fixture).allEvents();
    }

    /** At least one thread-leak finding was reported, and every one was a prompt. */
    private static void assertOnlyPrompts(String why) {
        List<Violation> leaks = VIOLATIONS.stream().filter(v -> DETECTOR.equals(v.detector())).toList();
        assertFalse(leaks.isEmpty(), why + ", but before @AfterAll the thread was alive and must be a prompt");
        assertTrue(leaks.stream().allMatch(ThreadStoppedInTeardownTest::isPrompt),
                why + ", so the only finding is the prompt made before it ran: " + leaks);
    }

    private static org.junit.platform.testkit.engine.EngineExecutionResults capture(Class<?> fixture) {
        REPORTS.clear();
        VIOLATIONS.clear();
        AsyncTestListener capture = new AsyncTestListener() {
            @Override
            public void onDetectorReport(String detectorName, String report) {
                REPORTS.put(detectorName, report);
            }

            @Override
            public void onViolation(Violation violation) {
                VIOLATIONS.add(violation);
            }
        };
        try (AsyncTestListenerRegistry.Registration r = AsyncTestListenerRegistry.registerScoped(capture)) {
            return EngineTestKit.engine("junit-jupiter").selectors(selectClass(fixture)).execute();
        }
    }
}
