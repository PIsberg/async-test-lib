package se.deversity.asynctest.runner;

import org.jspecify.annotations.Nullable;
import org.opentest4j.TestAbortedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.deversity.vibetags.annotations.AIAudit;
import se.deversity.vibetags.annotations.AICore;
import se.deversity.vibetags.annotations.AILoadBearing;
import se.deversity.vibetags.annotations.AIThreadSafe;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AgentThreadHooks;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.BodyThreadFailures;
import se.deversity.asynctest.AsyncTestListenerRegistry;
import se.deversity.asynctest.BeforeEachInvocation;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.Preset;
import se.deversity.asynctest.benchmark.BenchmarkRecorder;
import se.deversity.asynctest.benchmark.BenchmarkRegressionException;
import se.deversity.asynctest.diagnostics.AtomicityValidator;
import se.deversity.asynctest.diagnostics.DeadlockDetector;
import se.deversity.asynctest.diagnostics.DaemonThreadHygieneDetector;
import se.deversity.asynctest.diagnostics.ExecutorShutdownDetector;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.HeldLocks;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.JfrPinningStream;
import se.deversity.asynctest.diagnostics.MemoryModelValidator;
import se.deversity.asynctest.diagnostics.Phase1DetectorSet;
import se.deversity.asynctest.diagnostics.ThreadLeakDetector;
import se.deversity.asynctest.diagnostics.UnstructuredCoroutineLeakDetector;
import se.deversity.asynctest.diagnostics.VirtualThreadPinningDetector;
import se.deversity.asynctest.diagnostics.VirtualThreadStressConfig;
import se.deversity.asynctest.telemetry.ControlledSchedule;
import se.deversity.asynctest.telemetry.Perturbation;
import se.deversity.asynctest.telemetry.TelemetryBridge;
import se.deversity.asynctest.telemetry.TelemetryRegistry;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Orchestrates the N-invocations × M-threads test execution pattern for
 * {@code @AsyncTest} methods.
 *
 * <p><strong>Responsibilities:</strong>
 * <ul>
 *   <li>Set up Phase 1 (via {@link Phase1DetectorSet}) and Phase 2 (via
 *       {@link AsyncTestContext}) detectors for the test run</li>
 *   <li>Run the test body N×M times using a {@link CyclicBarrier} to force
 *       maximum thread contention on each invocation</li>
 *   <li>Collect and report failures from all threads</li>
 *   <li>Print detector reports on failure or timeout</li>
 *   <li>Manage optional benchmarking</li>
 * </ul>
 *
 * <p>This class is intentionally stateless — all state lives in the per-call
 * local variables of {@link #execute}.
 *
 * Core execution engine for {@code @AsyncTest} methods.
 * 
 * <p>This runner executes the test method multiple times concurrently, using a 
 * {@link java.util.concurrent.CyclicBarrier} to maximize thread contention and 
 * expose race conditions. It also integrates with the detector ecosystem to monitor 
 * for deadlocks, livelocks, visibility issues, and more.
 * 
 * @since 1.0.0
 */
@AICore(
    sensitivity = "Critical",
    note = "Core stress-test execution engine. The CyclicBarrier pattern forces maximum thread contention. Timeout logic and AsyncTestContext install/uninstall are carefully calibrated — subtle changes introduce flaky tests or missed detector activations."
)
@AIAudit(checkFor = {"Thread Safety issues", "Resource Leaks"})
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER, note = "Coordinates concurrency using CyclicBarrier to maximize thread contention.")
public class ConcurrencyRunner {

    private static final Logger log = LoggerFactory.getLogger(ConcurrencyRunner.class);

    /**
     * The system property that, set to {@code true}, attributes an access on a thread no run owns
     * to the run while it is the only one in progress (#2096). Read at each run's start.
     */
    static final String ATTRIBUTE_UNOWNED_THREADS = "asynctest.attributeUnownedThreads";

    /**
     * Whether the JUnit engine running the calling thread's test runs tests in parallel, for the
     * length of one run: set by {@code AsyncTestInvocationInterceptor} around it (#2252). Unset for
     * {@code AsyncTestRunner.run}, which no JUnit configuration describes.
     */
    private static final ThreadLocal<Boolean> JUNIT_PARALLEL = new ThreadLocal<>();

    /** One-shot latch for {@code runner.telemetry.unowned-refused}: its inputs are fixed for the JVM (#2252). */
    private static final java.util.concurrent.atomic.AtomicBoolean UNOWNED_REFUSED_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Internal: tells the runs this thread starts next whether JUnit runs tests in parallel, read
     * from {@code junit.jupiter.execution.parallel.enabled} (#2252); {@code false} forgets it. Called
     * by the JUnit extension around each run. Under parallel execution
     * {@code -Dasynctest.attributeUnownedThreads=true} is refused: {@link RunOverlap} counts only
     * {@code @AsyncTest} runs, so an ordinary {@code @Test} running beside the run would be taken as
     * the run's. Not part of the test-author API.
     *
     * @param parallel whether JUnit parallel execution is enabled
     */
    public static void junitParallel(boolean parallel) {
        if (parallel) {
            JUNIT_PARALLEL.set(Boolean.TRUE);
        } else {
            JUNIT_PARALLEL.remove();
        }
    }

    /** Set by {@link #executeBeforeTeardown} for the length of its {@link #execute} call. */
    private static final ThreadLocal<Boolean> TEARDOWN_FOLLOWS = new ThreadLocal<>();

    /** Set by {@link #executeForCodeIn} for the length of its {@link #execute} call. */
    private static final ThreadLocal<Class<?>> CODE_UNDER_TEST = new ThreadLocal<>();

    /** Set by {@link #executeForCodeIn(ReflectiveInvocationContext, AsyncTestConfig, Class, String)} for the length of its {@link #execute} call. */
    private static final ThreadLocal<String> DISPLAY_NAME = new ThreadLocal<>();

    static String displayNameOf(Method testMethod) {
        String base = DISPLAY_NAME.get();
        return base != null && !base.isBlank() ? base : testMethod.getName();
    }

    /**
     * The check {@link #afterTeardown} makes once the test's {@code @AfterEach} methods have run,
     * left on the test thread by the {@link #execute} call before it (#996), until
     * {@link #takeTeardown} takes it off.
     */
    private static final ThreadLocal<PendingTeardown> PENDING_TEARDOWN = new ThreadLocal<>();

    /**
     * What {@link #afterTeardown} needs: the run's executor detector, holding its "never shut
     * down" verdicts (#996), its thread-leak detector, holding its "still alive" ones (#1576), and
     * its daemon-hygiene detector, holding its own "still alive" ones (#1601), and its coroutine-leak
     * detector, holding its "still active" ones (#2193), each absent when disabled, and whether the
     * run reached the failOn gate, which only then applies to them.
     */
    private record PendingTeardown(@Nullable ExecutorShutdownDetector detector,
                                   @Nullable ThreadLeakDetector threads,
                                   @Nullable DaemonThreadHygieneDetector daemons,
                                   @Nullable UnstructuredCoroutineLeakDetector coroutines, AsyncTestConfig config,
                                   Method testMethod, boolean gate) { }

    /**
     * One-shot latch for the {@code runner.agent.absent} INFO event in {@link #execute}.
     * The agent's absence is a JVM-global fact, so announcing it on every {@code @AsyncTest}
     * in a large suite would only add noise; announcing it never leaves the user believing
     * detectors observed accesses that nothing recorded. Package-visible so the log-contract
     * test can rearm it.
     */
    static final java.util.concurrent.atomic.AtomicBoolean AGENT_ABSENCE_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Said once per JVM, for the same reason as {@link #AGENT_ABSENCE_LOGGED}: a detector that
     * is enabled but cannot observe anything in this configuration.
     *
     * <p>A platform thread inherits its daemon flag from the thread that created it, and every
     * worker this runner hands a body to is daemon: virtual threads always are, and the platform
     * workers were made daemon so that a deadlocked one could not hold the JVM open (#479). So
     * every {@code new Thread(...)} started from a test body is already daemon before the body
     * can get it wrong, in either thread mode, and {@code DaemonThreadHygieneDetector} skips
     * exactly those. A user who switches the detector on and gets a clean report has learned
     * nothing, and has no way to tell that from a report meaning their code is fine.
     *
     * <p>What is left is worth naming in the hint, because it is the difference between a limit
     * and a dead detector: a {@code ThreadFactory} that sets the flag itself decides it whoever
     * calls it, and {@code Executors.defaultThreadFactory()}, the factory behind every JDK thread
     * pool, sets it to false. A leaked pool thread is still reported. See issues #352 and #479,
     * and {@code DaemonThreadHygieneObservabilityTest}, which pins both directions.
     *
     * <p>Package-visible so the log-contract test can rearm it.
     */
    static final java.util.concurrent.atomic.AtomicBoolean DAEMON_HYGIENE_INERT_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * One-shot latch for the {@code runner.selection.partial} INFO event in {@link #execute}
     * (#956). Since 1.13.0 a bare {@code @AsyncTest} runs the {@code ESSENTIALS} preset where
     * 1.12 ran every detector, and a test that passed before passes after with nothing saying
     * fewer detectors looked; {@code runner.config} says it, but only at DEBUG. Once per JVM,
     * for the same reason as {@link #AGENT_ABSENCE_LOGGED}: per test, a suite of bare
     * annotations would repeat it hundreds of times. Package-visible so the log-contract test
     * can rearm it.
     */
    static final java.util.concurrent.atomic.AtomicBoolean PARTIAL_SELECTION_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Latches the one-shot announcement that {@code DeadlockDetector} cannot see the runner's
     * own workers.
     *
     * <p>The detector asks {@code ThreadMXBean.findDeadlockedThreads()}, which reports platform
     * threads. The runner's workers are virtual threads by default, so a circular monitor wait
     * between them - which is the whole premise of {@code @AsyncTest}, eight threads colliding
     * on one subject - is not in the cycle JMX can close, and the report comes back clean.
     * Measured on {@code examples/06-deadlock}, whose subject deadlocks on a lock pair: silent
     * with the default runner, "CIRCULAR DEADLOCK DETECTED" with
     * {@code @AsyncTest(useVirtualThreads = false)}, same code both times.
     *
     * <p>Both flags default to on, so this is the configuration everybody runs. The thread dump
     * the timeout path prints is still printed and still shows the stuck threads; what is
     * missing is the finding, and with it the difference between "no deadlock" and "no deadlock
     * that this can see". Announced for the same reason as the daemon-hygiene case below.
     *
     * <p>Package-visible so the log-contract test can rearm it.
     */
    static final java.util.concurrent.atomic.AtomicBoolean DEADLOCK_INERT_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** See {@link #resolveTimeoutMultiplier()}. */
    private static final String TIMEOUT_MULTIPLIER_PROPERTY = "async-test.timeout.multiplier";

    /** See {@link #resolveTimeoutMultiplier()}. */
    private static final String TIMEOUT_MULTIPLIER_ENV_VAR = "ASYNC_TEST_TIMEOUT_MULTIPLIER";

    /** See {@link #resolveQuiesceGraceMillis()}. */
    private static final String QUIESCE_GRACE_PROPERTY = "async-test.quiesce.grace.ms";

    /** Default for {@link #resolveQuiesceGraceMillis()}. */
    private static final long DEFAULT_QUIESCE_GRACE_MS = 2_000L;

    /** The widest run moved to platform threads while the carriers are held (#1786). */
    private static final int MAX_PLATFORM_FALLBACK = 256;

    /** Name prefix for worker threads — see the executor construction in {@link #execute}. */
    private static final String WORKER_THREAD_PREFIX = "async-test-worker-";

    /**
     * Numbers workers JVM-wide, so no two runs share a worker name (#861). A detector that
     * identifies a lock's holder by thread name otherwise reads another parallel run's live
     * {@code async-test-worker-0} as this run's finished one. A number, not a run id in the name,
     * because a baseline fingerprint masks digits and committed lines read
     * {@code async-test-worker-#}.
     */
    private static final java.util.concurrent.atomic.AtomicLong WORKER_SEQUENCE =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * Runs {@code testMethod} N×M times (see the class Javadoc), scaling
     * {@link AsyncTestConfig#timeoutMs} by {@link #resolveTimeoutMultiplier()} before it
     * becomes the effective budget for the overall deadline, each round's timeout, and —
     * transitively, since both are derived from the round timeout — the {@code CyclicBarrier}
     * await and the async-body {@code CompletionStage} wait. See
     * {@link #resolveTimeoutMultiplier()} for the CI-scaling mechanism itself.
     *
     * @param invocationContext the JUnit invocation context carrying the test instance and method to run
     * @param config the resolved configuration deciding threads, rounds, timeout and detectors
     *
     * @throws Throwable the failure from the test body, unwrapped, or an {@link AssertionError}
     *     raised by the timeout path or the {@code failOn} gate, or a
     *     {@link se.deversity.asynctest.benchmark.BenchmarkRegressionException} when
     *     {@code failOnBenchmarkRegression} is set and the run regressed, thrown after every round
     *     passed and the {@code failOn} gate let the run through
     */
    public static void execute(ReflectiveInvocationContext<Method> invocationContext,
                               AsyncTestConfig config) throws Throwable {

        // Process-wide license check — cached by config fingerprint, so this is
        // a ConcurrentHashMap hit after the first invocation per JVM.
        LicenseGuard.check(config);

        UninstrumentedRounds.after(config, displayNameOf(invocationContext.getExecutable()),
                pass -> execute(invocationContext, config, pass));
    }

    /**
     * Makes the rounds of one pass, with an executor, a context and a time budget of its own.
     *
     * @param pass which rounds, and whether the detectors watch them; when they do not, nothing is analysed or gated
     */
    @AILoadBearing(
        invariant = "The timeoutAlreadyReported flag, and the per-step guarded cleanup in the "
                  + "finally block, are both deliberate. A pre-round deadline check throws an "
                  + "error that has already been through timeoutError(), and each cleanup step is "
                  + "wrapped in its own try so one failure cannot suppress the next.",
        breaksIf = "The flag is removed as redundant — the catch block then sends the same error "
                 + "through timeoutError() a second time, producing two onTimeout callbacks and "
                 + "two copies of every report for one timeout. Or the cleanup steps are merged "
                 + "into one try, at which point a failing AsyncTestContext.uninstall() skips the "
                 + "latch.countDown() and the round waits out its timeout for nothing."
    )
    private static void execute(ReflectiveInvocationContext<Method> invocationContext,
                                AsyncTestConfig config, UninstrumentedRounds.Pass pass) throws Throwable {

        // Before the benchmark recorder, so its baselines carry the thread count actually used.
        final int actualThreads = threadCountFor(config);
        // A controlled schedule runs one worker at a time, so virtual workers buy it nothing, and
        // on JDK 21 a virtual worker the schedule parks inside synchronized pins its carrier: with
        // enough of them the worker granted the next turn has no carrier left to run on.
        final long accessesBefore = TelemetryRegistry.trackedAccesses();
        final @Nullable SerialBodies serial = SerialBodies.ifRequested();
        final boolean controlled = config.controlledSchedule && serial == null && pass.watched();
        final boolean virtualWorkers = config.useVirtualThreads && !controlled
                && carriersAreFree(invocationContext.getExecutable(), actualThreads, config.timeoutMs);

        @Nullable BenchmarkRecorder benchmarkRecorder = config.enableBenchmarking && pass.watched()
                ? newBenchmarkRecorder(invocationContext, config, actualThreads)
                : null;
        @Nullable BenchmarkRegressionException benchmarkRegression = null;

        // Phase 2 context — shared across all threads for this test run
        AsyncTestContext phase2Context = new AsyncTestContext(config);

        // Memoizes phase2Context.analyzeAll() so it runs at most once per execute(),
        // regardless of how many report/gate call sites need the result — see the
        // RunReporter.Phase2Analysis Javadoc.
        RunReporter.Phase2Analysis phase2Analysis = new RunReporter.Phase2Analysis(phase2Context,
                displayNameOf(invocationContext.getExecutable()), pass.watched());

        // Phase 1 + Phase 3 detectors — grouped in a value-holder to avoid
        // long parameter lists in helper methods. Passing phase2Context lets these
        // detectors reuse phase2Context's DetectorRegistry-backed instances instead of
        // constructing disconnected duplicates (see Phase1DetectorSet.from javadoc).
        Phase1DetectorSet phase1 = Phase1DetectorSet.from(config, phase2Context);

        // Attach the agent before isRunning() is consulted below, so a user with the agent artifact
        // on the test classpath (or -Dasynctest.agent=...) gets the pipeline running for this very
        // run rather than the next one. Self-attach retransforms already-loaded classes, so test
        // classes loaded before this point are still woven.
        @Nullable Class<?> codeUnderTest = CODE_UNDER_TEST.get();
        AgentAutoAttach.attachIfRequested(codeUnderTest != null ? codeUnderTest : invocationContext.getTargetClass());
        AtomicityValidator telemetryTarget = pass.watched() ? phase2Context.sharedAtomicityValidator() : null;
        boolean telemetryRunning = telemetryTarget != null && TelemetryRegistry.isRunning();
        // The JVM's jdk.VirtualThreadPinned events are filtered by the same worker set, plus the
        // threads the workers started when the agent attributes them (#983). Only a virtual thread
        // can pin, so platform workers leave the feed off unless the agent is there to attribute
        // a virtual thread the body starts.
        @Nullable VirtualThreadPinningDetector pinningTarget =
                pass.watched() && (virtualWorkers || TelemetryRegistry.isRunning())
                        ? phase2Context.sharedVirtualThreadPinningDetector()
                        : null;
        // The deadlock detector reads the same set to tell this run's deadlock from one that forms
        // in another run in progress at the same time (#1385).
        @Nullable Set<Long> workerThreadIds = (telemetryRunning || pinningTarget != null || config.detectDeadlocks)
                ? ConcurrentHashMap.newKeySet()
                : null;

        announceBlindSpots(config, telemetryTarget != null, virtualWorkers,
                displayNameOf(invocationContext.getExecutable()));

        validateMemoryModelIfRequested();

        // This run's own workers, kept so a stuck one can be shown with its stack: the JVM's
        // list of all threads leaves out virtual threads, which are the default (#1840).
        Set<Thread> liveWorkers = ConcurrentHashMap.newKeySet();
        // Every worker made, until it has ended and a later round retires it from the clocks
        // (#1857), and the ids retired, the threads the bodies started included (#1861), which
        // the run forgets again when it ends.
        Set<Thread> madeWorkers = ConcurrentHashMap.newKeySet();
        List<Long> retiredThreads = new ArrayList<>();
        ExecutorService executor = newWorkerExecutor(virtualWorkers, actualThreads, liveWorkers, madeWorkers);

        // setAccessible once per test, not once per invocation round
        Method testMethod = invocationContext.getExecutable();
        testMethod.setAccessible(true);
        // What the events call the run: the name a programmatic run was given (#2349).
        String testName = displayNameOf(testMethod);

        // A pool the test class closes in @AfterEach is closed after analysis, so the "never shut
        // down" verdict waits for afterTeardown when JUnit will call it (#996), and so does the
        // "still alive" verdict on a thread teardown stops (#1576), and the daemon-hygiene finding on
        // a non-daemon one (#1601). Left on this thread ungated
        // now, so a failed run still reports them, and gated once the run passes the gate.
        boolean teardownFollows = Boolean.TRUE.equals(TEARDOWN_FOLLOWS.get());
        // Read once, for this run only: a run nested on this thread, as the linearizability shrink's
        // probes are, has no teardown of its own to wait for, and holding there would replace this
        // run's pending judgement with the probe's whenever this run then failed (#2087 review).
        TEARDOWN_FOLLOWS.remove();
        @Nullable ExecutorShutdownDetector heldShutdowns =
                teardownFollows ? phase2Context.sharedExecutorShutdownDetector() : null;
        @Nullable ThreadLeakDetector heldThreads =
                teardownFollows ? phase2Context.sharedThreadLeakDetector() : null;
        if (heldShutdowns != null) {
            heldShutdowns.holdUnclosedUntilTeardown();
        }
        @Nullable DaemonThreadHygieneDetector heldDaemons =
                teardownFollows ? phase2Context.sharedDaemonThreadHygieneDetector() : null;
        if (heldThreads != null) {
            heldThreads.holdAliveUntilTeardown();
        }
        if (heldDaemons != null) {
            heldDaemons.holdAliveUntilTeardown();
        }
        // ... and the coroutines a scope the test class cancels in teardown launched (#2193).
        @Nullable UnstructuredCoroutineLeakDetector heldCoroutines =
                teardownFollows ? phase2Context.sharedUnstructuredCoroutineLeakDetector() : null;
        if (heldCoroutines != null) {
            heldCoroutines.holdActiveUntilTeardown();
        }
        boolean heldForTeardown = heldShutdowns != null || heldThreads != null || heldDaemons != null
                || heldCoroutines != null;
        if (heldForTeardown) {
            PENDING_TEARDOWN.set(new PendingTeardown(heldShutdowns, heldThreads, heldDaemons, heldCoroutines,
                    config, testMethod, false));
        }

        // Discover @BeforeEachInvocation / @AfterEachInvocation methods once
        Object testInstance = invocationContext.getTarget().orElse(null);
        List<Method> beforeInvocationMethods =
                findLifecycleMethods(testInstance, BeforeEachInvocation.class, true);
        List<Method> afterInvocationMethods =
                findLifecycleMethods(testInstance, AfterEachInvocation.class, false);

        // Single choke point where config.timeoutMs becomes the effective budget: every
        // downstream timing value (deadlineNanos below, each round's remainingMs, the
        // CyclicBarrier await in createBarrier, and the CompletionStage wait in
        // RoundRunner.invokeBody) is derived from effectiveTimeoutMs, never from
        // config.timeoutMs directly, so scaling happens exactly once per execute() call.
        double timeoutMultiplier = resolveTimeoutMultiplier();
        long effectiveTimeoutMs = scaledTimeoutMs(config.timeoutMs, timeoutMultiplier);

        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveTimeoutMs);

        // Replay-seed source: explicit @AsyncTest(replaySeed=N) makes every
        // round use N; default 0 generates a fresh seed per round so failures
        // are reproducible after the runner logs the value. The rounds' seeds are drawn from one
        // run seed, printed too, so the rounds before a failing one can be repeated (#2108).
        long runSeed = runSeedFor(config);
        java.util.random.RandomGenerator seedSource = (config.replaySeed != 0L)
                ? null
                : new java.util.Random(runSeed);
        if (pass.watched()) {
            narrateRunConfig(config, testName, actualThreads, virtualWorkers,
                    timeoutMultiplier, effectiveTimeoutMs, runSeed, serial != null);
        }
        long currentSeed = 0L;
        // The last controlled round's schedule, read by the failure report: who ran when in it, and whether
        // the printed seed replays that, which depends on whether all of it was scheduled.
        ControlledSchedule lastSchedule = null;
        // Over every round so far: a replayed run repeats an interleaving only where all of it was.
        RunReporter.Unscheduled unscheduled = RunReporter.Unscheduled.NONE;
        // How many race windows each worker slot met in its last body, so each perturbed round
        // spreads its pauses over the windows a body actually has (#2042).
        java.util.concurrent.atomic.@Nullable AtomicIntegerArray perturbWindows =
            config.perturb && serial == null ? Perturbation.newWindows(actualThreads) : null;
        // Which worker each round interrupts, and when, learns from the last round's bodies (#2041).
        @Nullable InterruptInjection injection = config.injectInterrupts && serial == null && pass.watched()
            ? new InterruptInjection(actualThreads, phase2Context::interruptingWorker, phase2Context::interruptingTasks)
            : null;
        boolean unpointedLogged = false;

        RoundRunner rounds = new RoundRunner(invocationContext, testMethod, actualThreads, executor,
                phase1, phase2Context, virtualWorkers, workerThreadIds, serial);

        // Set by the pre-round deadline check below, read by the catch block: the error it
        // throws has already been through RunReporter.timeoutError() — listeners notified, thread dump
        // printed, detector reports flushed. Its message then satisfies
        // isTimeoutLike, so without this flag the catch sent it through timeoutError a
        // second time and one timeout produced two onTimeout callbacks and two copies of
        // every report. (RunReporter.Phase2Analysis already memoized the analysis itself; nothing
        // around it was memoized.)
        boolean timeoutAlreadyReported = false;

        // How far the run got, for what a timeout says about it (#1386). Replaced at each round's
        // start; read on the timeout paths below.
        RunProgress progress = new RunProgress(0, pass.rounds(), effectiveTimeoutMs);

        // Opened immediately before the try whose finally closes it, so nothing can throw in
        // between and leave a JFR recording running for the life of the JVM. start() never
        // throws: without a usable JFR it returns null and the detector keeps its recorded feed.
        @Nullable JfrPinningStream pinningStream = (pinningTarget != null && workerThreadIds != null)
                ? JfrPinningStream.start(pinningTarget, workerThreadIds, phase2Context.spawnedThreadIds(),
                        testName)
                : null;
        phase2Analysis.drainBeforeAnalysis(pinningStream);

        // -Dasynctest.attributeUnownedThreads=true, decided here, before anything JVM-wide is taken
        // that the try below releases, so the warning cannot leave it held: refused under JUnit
        // parallel execution, where an ordinary @Test beside the run, which RunOverlap does not
        // count, would be taken as the run's (#2252). Warned once per JVM: both inputs are fixed.
        boolean attributingUnowned = Boolean.getBoolean(ATTRIBUTE_UNOWNED_THREADS);
        if (attributingUnowned && Boolean.TRUE.equals(JUNIT_PARALLEL.get())) {
            attributingUnowned = false;
            if (UNOWNED_REFUSED_LOGGED.compareAndSet(false, true)) {
                log.warn("runner.telemetry.unowned-refused test={} "
                        + "reason=\"asynctest.attributeUnownedThreads is set but "
                        + "junit.jupiter.execution.parallel.enabled is true, and only @AsyncTest runs count "
                        + "as overlapping, so an ordinary @Test beside a run would be taken as its own\" "
                        + "hint=\"run the suite that needs the option serially, with parallel execution "
                        + "disabled; @Isolated or same_thread modes do not lift this\"",
                        testName);
            }
        }

        // Attach the agent's only consumer for the duration of this run.
        //
        // AsyncTestAgent weaves accessors and publishes every intercepted access to the
        // telemetry ring buffer; TelemetryRegistry drains that buffer to whatever callback is
        // registered, and TelemetryBridge is the callback that forwards events into this run's
        // AtomicityValidator. Nothing registered it, so premain's no-argument start() left the
        // callback null and the drain handed every event to a discard lambda: with the agent
        // attached, captured accesses were thrown away and no detector ever saw one.
        //
        // The filter is a live set rather than a snapshot because the workers do not exist
        // yet — the executor creates them per round, and under virtual threads each round
        // brings new ones — so each worker adds its own id as it starts.
        //
        // Gated on isRunning() so this costs nothing when the agent is absent: activate()
        // would otherwise start the drain thread for a pipeline with no producer. The
        // registry holds one callback, so two @AsyncTest runs executing concurrently in one
        // JVM would take it from each other; the per-run filter means the loser under-reports
        // rather than mis-attributing another run's threads.
        //
        // The callback slot is JVM-wide, so the bridge is activated immediately before the try
        // whose finally detaches it, like the stream above: nothing can throw in between and
        // leave it registered once this run is over.
        @Nullable TelemetryBridge telemetryBridge =
                (telemetryRunning && telemetryTarget != null && workerThreadIds != null)
                        ? TelemetryBridge.activateWithFilter(telemetryTarget, workerThreadIds::contains)
                        : null;

        // A thread the body starts that dies of an uncaught exception is the run's to report
        // (#1253). Process-wide state, so counted and restored in the finally below; installed
        // immediately before that try for the reason the stream above is opened there.
        BodyThreadFailures.install();
        // Whether another run overlapped this one decides whose a deadlock with no thread known to
        // be this run's is (#1385). Process-wide and counted like the handler above, so entered
        // right before the same try and exited in its finally.
        RunOverlap overlap = RunOverlap.enter();
        // The clocks forget the threads that ended before this run, whose accesses no detector of it
        // pairs with anything (#2342). Ended in the same finally.
        Runnable clocksEnd = HappensBefore.runStarted();
        // Opted in, an access on a thread no run owns counts as this run's while no other run is in
        // progress (#2096): the only way a task unwoven code hands to a pool, as the JDK's HttpClient
        // does, is seen at all. Off by default, since such a thread may be one an earlier run left.
        // Refused under JUnit parallel execution: decided above, before the bridge (#2252).
        if (telemetryBridge != null && attributingUnowned) {
            // Sticky per run: any overlap, even one that has ended, attributes nothing more, and the
            // runner's own thread (before/after-invocation hooks, listeners) is never a stranger.
            telemetryBridge.attributeUnownedThreads(() -> !overlap.overlappedNow(), Thread.currentThread().threadId());
        }
        // The same for the agent's hooks that ask whose run a thread works for: collections,
        // shared instances, executors and the threads such a thread starts (#2253).
        if (attributingUnowned) {
            phase2Context.attributeUnownedThreads(() -> !overlap.overlappedNow(), Thread.currentThread().threadId());
        }
        if (workerThreadIds != null) {
            phase2Context.attributeDeadlocks(workerThreadIds, overlap::overlapped);
        }
        try {
            for (int completed = 0; completed < pass.rounds(); completed++) {
                final int i = pass.first() + completed;
                long remainingMs = remainingMillis(deadlineNanos);
                progress = new RunProgress(completed, pass.rounds(), remainingMs);
                if (remainingMs <= 0) {
                    timeoutAlreadyReported = true;
                    printTimedOutRunSeed(config, controlled, runSeed, completed, actualThreads, unscheduled, null);
                    throw RunReporter.timeoutError(effectiveTimeoutMs, null, phase2Analysis,
                            config.detectDeadlocks, progress, timeoutNotes(virtualWorkers, accessesBefore)
                                    + SerialBodies.timeoutNote(serial, actualThreads));
                }

                // Seed for this round — fixed from annotation, or freshly drawn.
                currentSeed = (seedSource != null) ? seedSource.nextLong() : config.replaySeed;
                phase2Context.setReplaySeedForRound(currentSeed);

                long benchmarkStart = 0;
                if (benchmarkRecorder != null) {
                    benchmarkStart = benchmarkRecorder.recordInvocationStart();
                }

                // Which started threads have ended is decided before the round opens: one that ended
                // after markRoundStart could have recorded in the new round, and retiring it would
                // drop an entry that round's stamps need (#1861). Workers are done by now.
                long[] endedSpawned = phase2Context.takeEndedSpawnedThreads();
                markRoundStart(phase2Context, pinningStream);
                // After the flush above, which may still stamp the last round's events.
                retireEnded(madeWorkers, endedSpawned, retiredThreads);
                // Before the workers exist, so every one of them sees this round's rendezvous.
                phase2Context.openRendezvousForRound(actualThreads, remainingMs);
                AsyncTestListenerRegistry.fireInvocationStarted(i, actualThreads);
                long roundStartNanos = System.nanoTime();
                log.debug("runner.round.start test={} round={} seed={} remainingMs={}",
                    testName, i, currentSeed, remainingMs);
                // A failing before-hook fails the round but still gets its after-hooks, as JUnit
                // runs @AfterEach after a failing @BeforeEach: a hook that opened something before it
                // threw is cleaned up (#1477). The workers never start for that round.
                Throwable roundFailure = runBeforeHooks(testInstance, beforeInvocationMethods);
                // Opened immediately before the try whose finally closes it, so nothing can throw
                // in between and leave the JVM-wide open count raised for every later hook call.
                @Nullable ControlledSchedule schedule = controlled && roundFailure == null
                    ? ControlledSchedule.open(actualThreads, currentSeed, config.scheduleDepth, phase2Context)
                    : null;
                @Nullable Perturbation perturbation = perturbWindows != null && roundFailure == null
                    ? Perturbation.open(currentSeed, perturbWindows)
                    : null;
                InterruptInjection.@Nullable RoundInjection interrupts = null;
                try {
                    if (injection != null && roundFailure == null) {
                        // Inside the try: opening starts the injector thread, which can fail, and the
                        // round's after-hooks must still run.
                        interrupts = injection.open(currentSeed, i);
                    }
                    if (roundFailure == null) {
                        rounds.run(remainingMs, schedule, perturbation, interrupts);
                    }
                } catch (Throwable t) { // NOPMD - rethrown below; caught only to order teardown
                    roundFailure = t;
                } finally {
                    // A paused worker of a failed round stops pausing at its next point.
                    if (perturbation != null) {
                        perturbation.close();
                    }
                    if (interrupts != null) {
                        interrupts.close();
                        // A task a worker handed to a pool lost the round's interrupt, or an earlier one (#2077).
                        AssertionError lostInTask = injection == null ? null : injection.takeTaskLoss();
                        if (lostInTask != null && roundFailure == null) {
                            roundFailure = lostInTask;
                        }
                        if (log.isDebugEnabled()) {
                            log.debug("runner.interrupt test={} round={} target={} delivered={} site=\"{}\"",
                                testName, i, interrupts.target(), interrupts.landed(), interrupts.siteOrNone());
                        }
                    }
                    // First, so a worker of a timed-out round still waiting for a turn is released
                    // before the quiesce below waits for it to stop.
                    if (schedule != null) {
                        lastSchedule = schedule;
                        ControlledSchedule.Summary closed = phase2Context.closeScheduleOfRound(schedule, closeSchedule(schedule, testName, i, currentSeed));
                        unscheduled = unscheduled.plus(closed);
                        if (closed.steps() == 0 && !unpointedLogged) {
                            unpointedLogged = true;
                            announceUnpointedSchedule(testName);
                        }
                    }
                    // Quiesce before teardown when the round failed. RoundRunner.run
                    // throws right after future.cancel(true), and cancellation only requests
                    // interruption: workers can still be unwinding inside the test body. Running
                    // after-hooks then would tear down state a live worker is still touching, and
                    // a hook that blocks on worker-held state would hang the runner thread with
                    // the deadline loop already exited and nothing left to bound it.
                    if (roundFailure != null) {
                        quiesceWorkers(executor, testMethod, liveWorkers);
                    }
                    roundFailure = runAfterHooks(testInstance, afterInvocationMethods, roundFailure);
                }
                if (roundFailure != null) {
                    throw roundFailure;
                }
                long roundDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - roundStartNanos);
                log.debug("runner.round.done test={} round={} seed={} durationMs={}",
                    testName, i, currentSeed, roundDurationMs);
                AsyncTestListenerRegistry.fireInvocationCompleted(i, roundDurationMs);

                if (benchmarkRecorder != null) {
                    benchmarkRecorder.recordInvocationEnd(benchmarkStart);
                }
            }
            // What fails from here on fails after the last round, not in it.
            progress = new RunProgress(pass.rounds(), pass.rounds(), remainingMillis(deadlineNanos));
            // A thread the body started without joining it can fail after its round was checked.
            // Give the ones the agent saw started a moment to end first, so one that fails just
            // after the last round is not missed (#1379).
            joinBriefly(phase2Context.spawnedThreadsAlive());
            List<Throwable> late = new ArrayList<>(phase2Context.takeBodyThreadAssertions());
            if (!late.isEmpty()) {
                throw buildMultiFailureError(late);
            }
            // A handed task that ended after the last round, before this check, lost its interrupt (#2077).
            AssertionError lostLate = injection == null ? null : injection.takeTaskLoss();
            if (lostLate != null) {
                throw lostLate;
            }
            // A run that interrupted nobody checked nothing, and must not pass as if it had.
            if (injection != null && injection.delivered() == 0) {
                throw injection.noneDelivered(config.invocations);
            }
        } catch (AssertionError e) {
            if (timeoutAlreadyReported) {
                // Thrown by the pre-round deadline check above, which already went through
                // RunReporter.timeoutError(): re-reporting it here would duplicate the onTimeout event,
                // the thread dump and every detector report for a single timeout. (No
                // quiescence needed either: the deadline check runs between rounds, when
                // every worker of the previous round has already counted down the latch.)
                throw e;
            }
            // A timed-out round leaves cancelled workers that may still be unwinding, and
            // the analysis below (timeoutError → printPhase2Reports → analyzeAll) reads
            // the detector state those workers are still writing. Torn reads produce wrong
            // findings, and a ConcurrentModificationException inside one detector is
            // contained by DetectorRegistry.ifIssue as a silently empty report — on
            // exactly the timeout runs where the diagnosis matters most. Quiesce first.
            // For an AssertionError from a completed round the workers have already
            // finished and this is a fast no-op. Every path here has also passed the
            // quiesce in the round's finally, so this call is redundant by construction:
            // PIT reports its deletion surviving, and that is expected rather than a
            // missing test (#426). It stays as the guard local to this branch.
            quiesceWorkers(executor, testMethod, liveWorkers);
            if (isTimeoutLike(e)) {
                printTimedOutRunSeed(config, controlled, runSeed, progress.roundsCompleted(), actualThreads, unscheduled, lastSchedule);
                throw RunReporter.timeoutError(effectiveTimeoutMs, e, phase2Analysis, config.detectDeadlocks,
                        progressAfter(e, progress), timeoutNotes(virtualWorkers, accessesBefore)
                                + SerialBodies.timeoutNote(serial, actualThreads));
            }
            RunReporter.printLine(SerialBodies.failedLine(serial, actualThreads, pass.watched() ? TelemetryRegistry.agentArguments() : null));
            // A listener's error from the reports rides on the run's own failure (#1579).
            RunReporter.reportFailure(e, currentSeed, actualThreads, lastSchedule, config.scheduleDepth,
                    failedRunSeedHint(config, controlled, runSeed, progress.roundsCompleted(), actualThreads, unscheduled),
                    phase2Analysis)
                .forEach(e::addSuppressed);
            throw e;
        } catch (TestAbortedException aborted) {
            // A failed assumption, in the body or a per-invocation hook, aborts the run as it aborts
            // a @Test (#1578): no failure event and no replay seed, since nothing failed. What the
            // rounds before it found is still printed, report-only, as on any run that stops early.
            quiesceWorkers(executor, testMethod, liveWorkers);
            RunReporter.printPhase2Reports(phase2Analysis).forEach(aborted::addSuppressed);
            throw aborted;
        } catch (Throwable t) {
            // Same quiescence rule as the AssertionError branch: this path is reachable
            // with every worker of the round still alive (e.g. the runner thread itself
            // interrupted out of latch.await by a JUnit-level timeout), and the reports
            // below must not read detector state that live workers are still writing.
            quiesceWorkers(executor, testMethod, liveWorkers);
            Throwable thrown = unwrap(t);
            RunReporter.printLine(SerialBodies.failedLine(serial, actualThreads, pass.watched() ? TelemetryRegistry.agentArguments() : null));
            RunReporter.reportFailure(t, currentSeed, actualThreads, lastSchedule, config.scheduleDepth,
                    failedRunSeedHint(config, controlled, runSeed, progress.roundsCompleted(), actualThreads, unscheduled),
                    phase2Analysis)
                .forEach(thrown::addSuppressed);
            throw thrown;
        } finally {
            // First, so nothing below can skip it: the set holds one run's workers at most (#1857).
            HappensBefore.unretire(retiredThreads.stream().mapToLong(Long::longValue).toArray());
            clocksEnd.run();
            BodyThreadFailures.uninstall();
            if (attributingUnowned) {
                phase2Context.attributeUnownedThreads(null, Thread.currentThread().threadId());
            }
            overlap.exit();
            shutDownWorkers(executor);
            AbandonedWorkers.remember(rounds.stillInBody(), displayNameOf(testMethod));
            // After the executor is down, so no producer is left to publish behind the flush.
            if (telemetryBridge != null) {
                detachTelemetry(telemetryBridge, testName);
            }
            announceUntrackedArrayAccesses(phase2Context.untrackedArrayAccesses(), testName);
            announceLocksetOverflows(phase2Context.locksetOverflows(), testName);
            announceUnreadablePool(phase2Context.unreadablePool(), testName);
            announceUnreadableAtomicHolder(phase2Context.unreadableAtomicHolder(), testName);
            if (pinningStream != null) {
                closePinningStream(pinningStream, testName);
            }
            if (benchmarkRecorder != null) {
                benchmarkRegression = completeBenchmark(benchmarkRecorder);
            }
        }

        // Nothing the runner can see failed, so a check the test makes next would have no seed to
        // name (#2106), and a replay that left the schedule would read as a fixed bug (#2370). Only
        // where the seed decides the interleaving.
        if (controlled) {
            RunReporter.printLine(RunReporter.passedSeedHint(config, drewRunSeed(config), runSeed, actualThreads, unscheduled));
        }

        // Success path only (the catch blocks above rethrow): analyze detectors,
        // surface findings to stderr and listeners, and apply the failOn gate.
        // Runs on the caller thread after all workers finished and the executor
        // shut down — no shared mutable state is touched concurrently. The failOn
        // gate is intentionally success-path-only; failure/timeout paths above are
        // report-only (see reportFailure and timeoutError).
        if (!pass.watched()) {
            return;
        }
        DormantDetectors.announce(phase2Context.namedAndNeverAskedFor(), testName,
                TelemetryRegistry.isRunning() || TelemetryRegistry.agentArguments() != null);
        RunReporter.analyzeAndGate(config, testMethod, phase2Analysis);
        if (heldForTeardown) {
            PENDING_TEARDOWN.set(new PendingTeardown(heldShutdowns, heldThreads, heldDaemons, heldCoroutines,
                    config, testMethod, true));
        }
        if (benchmarkRegression != null) {
            throw benchmarkRegression;
        }
        RunReporter.printLine(SerialBodies.passedLine(serial, config, testName, actualThreads));
    }

    /** {@return whether the runner picked this run's seed, so the user does not know it yet} */
    private static boolean drewRunSeed(AsyncTestConfig config) {
        return config.replaySeed == 0L && config.runSeed == 0L;
    }

    /**
     * {@return the seed this run draws its rounds' seeds from: the annotation's, or a fresh one; 0
     * when {@code replaySeed} pins every round and none is drawn}
     */
    private static long runSeedFor(AsyncTestConfig config) {
        if (!drewRunSeed(config)) {
            return config.runSeed;
        }
        long drawn = new java.util.SplittableRandom().nextLong();
        return drawn == 0L ? 1L : drawn; // 0 pasted into runSeed means "draw one"
    }

    /**
     * {@return the line a failed run prints about its run seed, or {@code null} when it adds nothing to
     * the failing round's own seed: no round completed before it, or {@code replaySeed} pins them all}
     */
    private static @Nullable String failedRunSeedHint(AsyncTestConfig config, boolean controlled, long runSeed,
                                                      int roundsBefore, int threads,
                                                      RunReporter.Unscheduled unscheduled) {
        if (config.runSeed != 0L) {
            return RunReporter.pinnedRunSeedHint();
        }
        return roundsBefore > 0 && drewRunSeed(config)
                ? RunReporter.failedRunSeedHint(runSeed, roundsBefore, threads, controlled,
                        config.scheduleDepth, unscheduled)
                : null;
    }

    /** Prints the seed of a run that timed out, unless the test already names one: no other line does. */
    private static void printTimedOutRunSeed(AsyncTestConfig config, boolean controlled, long runSeed,
                                             int roundsBefore, int threads, RunReporter.Unscheduled unscheduled,
                                             @Nullable ControlledSchedule timedOut) {
        if (drewRunSeed(config)) {
            System.err.println(RunReporter.timedOutRunSeedHint(runSeed, roundsBefore, threads, controlled, config.scheduleDepth, unscheduled));
        }
        RunReporter.printInterleaving(timedOut);
    }

    /**
     * {@return how many workers each round runs: the stress level's count when virtual-thread
     * stress mode is on, which overrides {@code threads}, otherwise {@code config.threads}}
     *
     * @param config the run's configuration
     */
    private static int threadCountFor(AsyncTestConfig config) {
        if (config.virtualThreadStressMode != null && !"OFF".equals(config.virtualThreadStressMode)) {
            return VirtualThreadStressConfig.StressLevel
                .valueOf(config.virtualThreadStressMode).threadCount;
        }
        return config.threads;
    }

    /**
     * {@return whether a virtual worker can run at all} An earlier run whose body spins keeps the
     * carriers for the life of the JVM, and this run would time out with nothing wrong in it, so
     * it uses platform threads instead and says why (#1786).
     *
     * @throws AssertionError when the run is too wide for platform threads and no carrier came free
     *                        within {@code timeoutMs}, so it could only time out (#1790)
     */
    private static boolean carriersAreFree(Method testMethod, int actualThreads, long timeoutMs)
            throws InterruptedException {
        Set<String> holders = AbandonedWorkers.testsHoldingTheCarriers();
        if (holders.isEmpty()) {
            return true;
        }
        if (actualThreads > MAX_PLATFORM_FALLBACK) {
            if (AbandonedWorkers.aVirtualThreadStarts(timeoutMs)) {
                return true; // a busy machine, not held carriers
            }
            throw new AssertionError(String.format(Locale.ROOT, "No virtual thread could start within %d ms"
                    + " because threads left by an earlier test (%s) are still running, and this run's %d threads"
                    + " are too many for platform threads. Make that test's spin loop end or park, or set"
                    + " useVirtualThreads = false on it.", timeoutMs, String.join(", ", holders), actualThreads));
        }
        log.warn("runner.carriers.held test={} heldBy={} hint=\"no virtual thread can start because threads "
                + "of that earlier test are still running, so this run uses platform threads; make that "
                + "test's spin loop end or park, or set useVirtualThreads = false on it\"",
            displayNameOf(testMethod), String.join(",", holders));
        return false;
    }

    /** How many tracked field accesses make a timed-out run one that may only have been slow. */
    private static final long MANY_ACCESSES = 5_000_000;

    /**
     * {@return what a timeout of this run says about workers earlier runs left behind, and about
     * the field accesses the agent tracked meanwhile (#1729), or ""}
     */
    private static String timeoutNotes(boolean virtualWorkers, long accessesBefore) {
        String workers = virtualWorkers ? AbandonedWorkers.timeoutNote() : "";
        long accesses = TelemetryRegistry.trackedAccesses() - accessesBefore;
        return accesses < MANY_ACCESSES ? workers : workers + String.format(Locale.ROOT,
                " About %,d field accesses were tracked during this run, and tracking slows each one down:"
                        + " the test may be slow rather than stuck. Give the agent a narrower includes=, do less"
                        + " work per body, or raise timeoutMs.", accesses);
    }

    /**
     * {@return a recorder labelled with the test's class, its display name and the thread count
     * actually used, which is not {@code config.threads} under stress mode}
     */
    private static BenchmarkRecorder newBenchmarkRecorder(ReflectiveInvocationContext<Method> invocationContext,
                                                          AsyncTestConfig config, int actualThreads) {
        Object testInstance = invocationContext.getTarget().orElse(null);
        String testClass = testInstance != null ? testInstance.getClass().getName() : "unknown";
        String testMethod = displayNameOf(invocationContext.getExecutable());
        return new BenchmarkRecorder(config, testClass, testMethod, actualThreads);
    }

    /**
     * Says, once per JVM each and at INFO, when an enabled detector is going to see less than its
     * name promises in this JVM.
     *
     * <p>INFO rather than DEBUG because the user each one affects does not have DEBUG on, and a
     * clean report from a detector that could not look reads as a clean bill of health. Each latch
     * is process-wide, so a suite of tests with the same gap hears about it once.
     *
     * @param config         the run's configuration
     * @param atomicityOn    whether the run has an atomicity validator to feed
     * @param virtualWorkers whether the round's workers are virtual threads
     * @param testName       the test method's name, for {@code test=}
     */
    private static void announceBlindSpots(AsyncTestConfig config, boolean atomicityOn,
                                           boolean virtualWorkers, String testName) {
        // The atomicity detector is enabled but the agent's telemetry pipeline is not
        // running: nothing auto-records field accesses, so the validator only sees what
        // the test body records explicitly. This silent gap is the most common reason a bare
        // @AsyncTest detects less than its detector count suggests.
        if (atomicityOn && !TelemetryRegistry.isRunning()
                && AGENT_ABSENCE_LOGGED.compareAndSet(false, true)) {
            log.info("runner.agent.absent test={} detector=AtomicityValidator "
                    + "hint=\"field accesses are not auto-recorded; start the test JVM with "
                    + "-javaagent:async-test-agent-<version>.jar (the README quick start has the "
                    + "build snippet), or record accesses explicitly via AsyncTestContext\"",
                testName);
        }

        // The daemon-hygiene detector is enabled, and every thread the body creates inherits the
        // daemon flag of a worker that is daemon in either thread mode — so the detector's rule
        // ("skip anything that was already daemon") has nothing left to judge for those threads.
        // Not conditioned on useVirtualThreads any more: that was the documented way to make the
        // detector work until the platform workers became daemon too (#479), and announcing it
        // only for virtual threads left the user who followed that advice with silence.
        // With Thread.setDaemon woven the detector judges the decision rather than the flag
        // (#731), so the limitation this announces does not hold and saying it would be wrong.
        if (config.detectDaemonThreadHygiene
                && !AgentThreadHooks.isThreadWeavingInstalled()
                && DAEMON_HYGIENE_INERT_LOGGED.compareAndSet(false, true)) {
            log.info("runner.detector.inert test={} detector=DaemonThreadHygieneDetector "
                    + "reason=\"the runner's workers are daemon threads in both thread modes "
                    + "(#479) and a thread inherits the daemon flag of the thread that created "
                    + "it, so a thread the body constructs is already daemon, and this detector "
                    + "only reports non-daemon threads\" hint=\"attach the agent with "
                    + "collections=true, which sees Thread.start and setDaemon, or record a "
                    + "thread whose factory "
                    + "sets the flag itself, such as Executors.defaultThreadFactory() or any JDK "
                    + "thread pool, or one created outside the body; otherwise read the report as "
                    + "'not observed' rather than 'clean'\"",
                testName);
        }

        // The deadlock detector is enabled, the runner is on virtual threads, and this JVM
        // cannot answer the question for them: findDeadlockedThreads() reports platform threads
        // and the JSON thread dump does not name monitors here either. A clean deadlock report is
        // the most reassuring output this library produces, and here it is not evidence of
        // anything.
        //
        // The capability check is what keeps this honest in both directions. On a JDK whose dump
        // does name monitors the detector reads the cycle out of it (issue #367) and nothing is
        // announced, because nothing is inert.
        if (config.detectDeadlocks && virtualWorkers
                && !DeadlockDetector.canSeeVirtualThreadDeadlocks()
                && DEADLOCK_INERT_LOGGED.compareAndSet(false, true)) {
            log.info("runner.detector.inert test={} detector=DeadlockDetector "
                    + "reason=\"findDeadlockedThreads() reports platform threads, and this "
                    + "JVM's thread dump does not name monitors either, so a cycle between the "
                    + "virtual workers cannot be seen here\" hint=\"set "
                    + "@AsyncTest(useVirtualThreads = false) on the test whose deadlock is "
                    + "between the runner's own threads, or read a clean report as 'not "
                    + "observed' rather than 'no deadlock'\"",
                testName);
        }
    }

    /**
     * Validates the JVM's own memory model when {@code -Dasynctest.validate.jmm=true}; off by
     * default.
     *
     * <p>It cost every test method ~70ms of sleeps and seven platform threads to check axioms
     * the JLS already guarantees, so on a working JVM it cannot find anything true. What it
     * could find was something false: the checks wait a fixed interval instead of joining, so a
     * loaded CI runner that does not schedule the writer in time produced "JMM validation of
     * test framework failed" at WARN — which this project's logging contract reserves for "a
     * human must act" — on precisely the machines where somebody is already hunting a flaky
     * concurrency failure. Kept behind a flag because it is genuinely useful when bringing the
     * library up on an unfamiliar JVM or an emulated architecture.
     */
    private static void validateMemoryModelIfRequested() {
        if (!Boolean.getBoolean("asynctest.validate.jmm")) {
            return;
        }
        MemoryModelValidator.ValidationResult jmmResult = new MemoryModelValidator().validate();
        if (!jmmResult.isValid()) {
            log.warn("JMM validation of test framework failed: {}", jmmResult);
        } else {
            log.debug("runner.jmm ok=true");
        }
    }

    /**
     * {@return the executor the rounds submit their workers to: one virtual thread per task, or
     * a fixed pool of {@code actualThreads} platform threads}
     *
     * <p>Workers carry the {@code async-test-worker-} prefix so thread dumps, deadlock reports
     * and the quiesce stack dump read as the harness's own workers instead of anonymous
     * {@code pool-N-thread-M} entries. Neither executor starts a thread before the first
     * submission, so one that is never used holds nothing.
     */
    private static ExecutorService newWorkerExecutor(boolean virtualWorkers, int actualThreads,
                                                     Set<Thread> liveWorkers, Set<Thread> madeWorkers) {
        return virtualWorkers
            ? Executors.newThreadPerTaskExecutor(
                namedWorkerFactory(Thread.ofVirtual().factory(), liveWorkers, madeWorkers))
            : Executors.newFixedThreadPool(actualThreads,
                namedWorkerFactory(Executors.defaultThreadFactory(), liveWorkers, madeWorkers));
    }

    /**
     * Retires from the happens-before clocks every worker of an earlier round that has ended
     * (#1857), and the threads the bodies started that had ended before this round opened
     * (#1861), in one call. Virtual workers are a new thread per body, and so is a helper a body
     * starts each time, so a clock passed through one shared field otherwise gained an entry per
     * body ever run, and a long run with many objects ran out of memory. The detectors pair only
     * accesses of one round, so no stamp built from here on needs those entries. A platform worker
     * serves every round and is never retired.
     */
    private static void retireEnded(Set<Thread> madeWorkers, long[] endedSpawned, List<Long> retiredThreads) {
        int before = retiredThreads.size();
        madeWorkers.removeIf(worker -> {
            if (worker.isAlive()) {
                return false;
            }
            retiredThreads.add(worker.threadId());
            return true;
        });
        for (long id : endedSpawned) {
            retiredThreads.add(id);
        }
        if (retiredThreads.size() > before) {
            HappensBefore.retire(retiredThreads.subList(before, retiredThreads.size()).stream()
                    .mapToLong(Long::longValue).toArray());
        }
    }

    /**
     * {@return {@code timeoutMs} scaled by {@code multiplier}, never below one millisecond, or
     * {@code timeoutMs} itself when the multiplier is exactly {@code 1.0}}
     */
    static long scaledTimeoutMs(long timeoutMs, double multiplier) {
        return (multiplier == 1.0)
            ? timeoutMs
            : Math.max(1L, Math.round(timeoutMs * multiplier));
    }

    /**
     * Logs {@code runner.config}, the one event carrying every value that decides how this test
     * runs, and, once per JVM at INFO, {@code runner.selection.partial} when the selection left
     * detectors out.
     *
     * <p>When a test behaves differently on CI than locally, {@code runner.config} is the
     * difference: the multiplier, the thread count actually used (stress mode overrides the
     * annotation) and whether the executor is virtual are all resolved in {@link #execute} and
     * nowhere else. The selection is there too: since 1.13.0 the same bare annotation runs 12
     * detectors where it ran 146 (#956), and a passing run is otherwise silent about how many
     * looked.
     */
    private static void narrateRunConfig(AsyncTestConfig config, String testName, int actualThreads,
                                         boolean virtualWorkers, double timeoutMultiplier,
                                         long effectiveTimeoutMs, long runSeed, boolean serial) {
        if (log.isDebugEnabled()) {
            log.debug("runner.config test={} threads={} invocations={} timeoutMs={} "
                    + "multiplier={} effectiveTimeoutMs={} virtualThreads={} stressMode={} "
                    + "replaySeed={} runSeed={} schedule={} scheduleDepth={} interrupts={} benchmarking={} detectors={} selection={}",
                testName, actualThreads, config.invocations, config.timeoutMs,
                timeoutMultiplier, effectiveTimeoutMs, virtualWorkers,
                config.virtualThreadStressMode, config.replaySeed, runSeed,
                serial ? "serial" : config.controlledSchedule ? "controlled" : config.perturb ? "perturbed" : "os",
                config.controlledSchedule && !serial ? config.scheduleDepth : 0,
                config.injectInterrupts && !serial ? "injected" : "off",
                config.enableBenchmarking,
                config.enabledDetectors().size(), selectionLabel(config.enabledDetectors()));
        }
        if (!PARTIAL_SELECTION_LOGGED.get()
                && config.enabledDetectors().size() < DetectorType.values().length
                && PARTIAL_SELECTION_LOGGED.compareAndSet(false, true)) {
            log.info("runner.selection.partial test={} detectors={} of={} selection={} "
                    + "hint=\"not every detector ran; -Dasync-test.detectAll=true runs all of them "
                    + "for one build without editing an annotation\"",
                testName, config.enabledDetectors().size(),
                DetectorType.values().length, selectionLabel(config.enabledDetectors()));
        }
    }

    /**
     * {@return what a resolved selection is, for {@code runner.config}: {@code all} for every
     * detector, a preset's name when the set is exactly that preset's, otherwise {@code custom}}
     *
     * <p>Read from the set alone, so it names what ran, not what the annotation said.
     *
     * @param enabled the run's resolved selection
     */
    static String selectionLabel(Set<DetectorType> enabled) {
        if (enabled.size() == DetectorType.values().length) {
            return "all";
        }
        for (Preset preset : Preset.values()) {
            if (!preset.isAll() && enabled.equals(preset.enabled())) {
                return preset.name();
            }
        }
        return "custom";
    }

    /**
     * Resolves the CI timeout-scaling multiplier applied to {@link AsyncTestConfig#timeoutMs}
     * for the current {@link #execute} call.
     *
     * <p><strong>Motivation:</strong> {@code timeoutMs} is a fixed per-test budget, but the
     * clock in {@link #execute} starts before {@code detectAll}'s ~120 detectors finish their
     * setup — overhead that is negligible on a fast, dedicated runner but can consume a
     * meaningful slice of a short (3-5s) budget on a slow or oversubscribed shared runner
     * (e.g. a 3-core macOS CI runner), producing a timeout that reflects runner speed rather
     * than a real concurrency bug. Rather than bumping every {@code @AsyncTest(timeoutMs=...)}
     * annotation across the suite, CI can scale every budget globally with one knob.
     *
     * <p><strong>Resolution order</strong> (first present wins):
     * <ol>
     *   <li>System property {@code async-test.timeout.multiplier} — set per-invocation via
     *       {@code -Dasync-test.timeout.multiplier=3}.</li>
     *   <li>Environment variable {@code ASYNC_TEST_TIMEOUT_MULTIPLIER} — unlike a system
     *       property passed on the {@code mvn} command line, an environment variable is
     *       automatically inherited by Surefire's forked test JVMs, which is why CI sets
     *       this one rather than {@code -D}.</li>
     *   <li>{@code 1.0} — identical to pre-multiplier behavior.</li>
     * </ol>
     *
     * <p>Parsing is defensive: a missing, blank, non-numeric, zero, or negative value falls
     * back to {@code 1.0} rather than throwing, so a CI misconfiguration degrades to today's
     * behavior instead of failing every test.
     *
     * <p>Resolved fresh on every {@link #execute} call — deliberately not cached in a
     * {@code static final} — so the property/env var can still be changed between test runs
     * within the same JVM (as the accompanying unit tests do).
     */
    static double resolveTimeoutMultiplier() {
        String raw = System.getProperty(TIMEOUT_MULTIPLIER_PROPERTY);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(TIMEOUT_MULTIPLIER_ENV_VAR);
        }
        if (raw == null || raw.isBlank()) {
            return 1.0;
        }
        try {
            double parsed = Double.parseDouble(raw.trim());
            return parsed > 0.0 ? parsed : 1.0;
        } catch (NumberFormatException e) {
            return 1.0;
        }
    }

    /**
     * {@link #execute} for a caller that will call {@link #afterTeardown}, or {@link #takeTeardown} as
     * the JUnit interceptor does, once the test instance's {@code @AfterEach} methods have run: the
     * "never shut down" verdict on an executor the run declared then waits until teardown (#996).
     *
     * @param invocationContext the JUnit invocation being run
     * @param config            the resolved configuration
     * @throws Throwable whatever {@link #execute} throws
     * @since 1.13.2
     */
    public static void executeBeforeTeardown(ReflectiveInvocationContext<Method> invocationContext,
                                             AsyncTestConfig config) throws Throwable {
        TEARDOWN_FOLLOWS.set(Boolean.TRUE);
        try {
            execute(invocationContext, config);
        } finally {
            TEARDOWN_FOLLOWS.remove();
        }
    }

    /**
     * {@link #execute} for a caller whose invocation context does not name the code under test, as
     * {@code AsyncTestRunner} does: its context points at the runner's own holder class, in a
     * package the agent never weaves. The default agent attach infers the package to weave from
     * {@code codeUnderTest} instead (#1042); nothing else reads it.
     *
     * @param invocationContext the invocation being run
     * @param config            the resolved configuration
     * @param codeUnderTest     a class in the caller's package, such as the body's own class
     * @param displayName       caller-chosen display name for reports, logs and baseline identity
     * @throws Throwable whatever {@link #execute} throws
     * @since 1.14.0
     */
    public static void executeForCodeIn(ReflectiveInvocationContext<Method> invocationContext,
                                        AsyncTestConfig config, Class<?> codeUnderTest,
                                        @Nullable String displayName) throws Throwable {
        // Saved and put back rather than removed: the shrink a failing history's gate runs is a
        // nested run on this same thread, inside the outer run's reporting, and removing the
        // outer run's name there sent its gate and baseline key out as #run (#1504).
        @Nullable Class<?> outerCode = CODE_UNDER_TEST.get();
        @Nullable String outerName = DISPLAY_NAME.get();
        CODE_UNDER_TEST.set(codeUnderTest);
        DISPLAY_NAME.set(displayName);
        try {
            execute(invocationContext, config);
        } finally {
            restore(DISPLAY_NAME, outerName);
            restore(CODE_UNDER_TEST, outerCode);
        }
    }

    /** Puts {@code outer} back in {@code local}, or empties it when there was nothing to put back. */
    private static <T> void restore(ThreadLocal<T> local, @Nullable T outer) {
        if (outer == null) {
            local.remove();
        } else {
            local.set(outer);
        }
    }

    /**
     * {@link #executeForCodeIn(ReflectiveInvocationContext, AsyncTestConfig, Class, String)} with
     * the executable's own name as the display name.
     *
     * @param invocationContext the invocation being run
     * @param config            the resolved configuration
     * @param codeUnderTest     a class in the caller's package, such as the body's own class
     * @throws Throwable whatever {@link #execute} throws
     * @since 1.14.0
     */
    public static void executeForCodeIn(ReflectiveInvocationContext<Method> invocationContext,
                                        AsyncTestConfig config, Class<?> codeUnderTest) throws Throwable {
        // No name of its own, so a nested run does not take over an outer run's name either.
        executeForCodeIn(invocationContext, config, codeUnderTest, null);
    }

    /**
     * Reports the executors the last {@link #executeBeforeTeardown} on this thread declared and the
     * test's {@code @AfterEach} methods did not shut down either (#996), and the threads its body
     * started that those methods did not stop either (#1576), non-daemon ones included (#1601),
     * and applies the failOn gate to them
     * when the run itself passed it. Does nothing when there was no such run.
     *
     * <p>Only a caller that runs teardown on the thread that ran the test can use this; one that
     * may not, as the JUnit extension under {@code @Timeout(threadMode = SEPARATE_THREAD)}, takes the
     * judgement with {@link #takeTeardown} instead (#2087).
     *
     * @since 1.13.2
     */
    public static void afterTeardown() {
        HeldTeardown held = takeTeardown();
        if (held != null) {
            held.judge();
        }
    }

    /**
     * {@return the judgement the last {@link #executeBeforeTeardown} on this thread held for after
     * teardown, removed from this thread, or {@code null} when there was no such run or it held
     * nothing}
     *
     * <p>Call it on the thread that ran the test, once {@link #executeBeforeTeardown} has returned or
     * thrown, and judge on whichever thread runs teardown. JUnit's {@code @Timeout(threadMode =
     * SEPARATE_THREAD)} runs the test on a thread of its own and {@code @AfterEach} on the test's, so
     * a judgement left on the first was never made and the leak it held went unreported (#2087).
     *
     * @since 1.15.2
     */
    public static @Nullable HeldTeardown takeTeardown() {
        PendingTeardown pending = PENDING_TEARDOWN.get();
        PENDING_TEARDOWN.remove();
        return pending == null ? null : new HeldTeardown(pending);
    }

    /**
     * One run's judgement held until after the test's teardown (#996, #1576, #1601), taken off the
     * thread that ran it by {@link #takeTeardown} so that another thread can make it (#2087). Make it
     * once, with {@link #judge} or {@link #deferUntilAfterAll}.
     *
     * @since 1.15.2
     */
    public static final class HeldTeardown {
        private final PendingTeardown pending;

        private HeldTeardown(PendingTeardown pending) {
            this.pending = pending;
        }

        /**
         * Judges what is still alive once the test's {@code @AfterEach} methods have run, as
         * {@link #afterTeardown} does.
         */
        public void judge() {
            judgeHeld(pending);
        }

        /**
         * {@link #judge} for a test class that declares {@code @AfterAll}, whose methods may still
         * stop a thread or pool the body started for a class-scoped fixture (#2080). What is still
         * alive is reported now, graded PROMPT and never gated, so an {@code @AfterAll} that asserts
         * on {@code AsyncFindings} still sees it. The returned actions, one per class around the test
         * that declares {@code @AfterAll}, nearest first, are for the extension to run after each
         * class's {@code @AfterAll} methods; each judges again what is alive then. The last, after the
         * outermost class, reports and gates that as {@link #judge} would. One before it reports at
         * the detector's tier with a note that an enclosing {@code @AfterAll} follows, and gates
         * nothing, because that class may still stop it (#2086). A listener that fails on any report
         * ({@code StrictModeListener}) fails only on the last, if that still finds the thread or pool.
         *
         * @param classes how many classes around the test declare {@code @AfterAll}, at least 1
         * @return the judgements to run after each of those classes' {@code @AfterAll}, nearest
         *         first, or an empty list when nothing is alive now, so nothing of the run is kept
         *         until the class ends
         */
        public List<Runnable> deferUntilAfterAll(int classes) {
            if (classes < 1) {
                throw new IllegalArgumentException("classes must be at least 1: " + classes);
            }
            AtomicReference<@Nullable AssertionError> held = new AtomicReference<>();
            if (!judgeCatching(pending, HeldStage.BEFORE_AFTER_ALL, held)) {
                return List.of();
            }
            List<Runnable> judgements = new ArrayList<>(classes);
            for (int i = 1; i < classes; i++) {
                judgements.add(() -> judgeCatching(pending, HeldStage.BEFORE_ENCLOSING_AFTER_ALL, held));
            }
            // The last judgement repeats both while anything is still alive. A strict listener
            // unregistered in @AfterAll is gone by then, so what it threw before is thrown instead,
            // unless that judgement threw on its own or found everything stopped.
            judgements.add(() -> {
                AssertionError before = held.get();
                if (judgeHeld(pending, HeldStage.FINAL) && before != null) {
                    throw before;
                }
            });
            return List.copyOf(judgements);
        }
    }

    /**
     * {@link #judgeHeld} for a judgement that gates nothing, keeping what a listener throws for the
     * judgement that gates, instead of failing on it now.
     *
     * @return whether anything was still alive
     */
    private static boolean judgeCatching(PendingTeardown pending, HeldStage stage,
                                         AtomicReference<@Nullable AssertionError> held) {
        try {
            return judgeHeld(pending, stage);
        } catch (AssertionError failure) { // NOPMD - a listener's held assertion or a strict detector check, thrown by the last judgement
            held.set(failure);
            return true;
        }
    }

    /**
     * Appended to a report made after a {@code @Nested} class's {@code @AfterAll} when an enclosing
     * class declares one too, which may still stop what is reported (#2086).
     */
    static final String ENCLOSING_AFTER_ALL_FOLLOWS = "  An enclosing class also declares @AfterAll:"
            + " judged again, and gated, once that has run.";

    /** Appended to a report the class's {@code @AfterAll} may still make wrong (#2080). */
    static final String AFTER_ALL_MAY_STOP = "  The test class declares @AfterAll, which may still stop it:"
            + " a prompt now, judged again once @AfterAll has run.";

    private static void judgeHeld(PendingTeardown pending) {
        judgeHeld(pending, HeldStage.FINAL);
    }

    /**
     * Which judgement of a held run this is, and so how its findings are graded, noted and gated
     * (#2080, #2086).
     */
    enum HeldStage {
        /** After the last teardown that may stop what is reported: the detector's grades, gated. */
        FINAL(null),
        /** After {@code @AfterEach}, an {@code @AfterAll} still to run: every finding PROMPT, nothing gated. */
        BEFORE_AFTER_ALL(AFTER_ALL_MAY_STOP),
        /** After a {@code @Nested} class's {@code @AfterAll}, an enclosing one still to run: the detector's tier, nothing gated. */
        BEFORE_ENCLOSING_AFTER_ALL(ENCLOSING_AFTER_ALL_FOLLOWS);

        private final @Nullable String note;

        HeldStage(@Nullable String note) {
            this.note = note;
        }
    }

    /**
     * {@return whether anything was still alive}, after reporting it as {@link #afterTeardown} does,
     * graded, noted and gated as {@code stage} says
     */
    private static boolean judgeHeld(PendingTeardown pending, HeldStage stage) {
        Map<String, String> reports = new LinkedHashMap<>();
        Map<String, List<se.deversity.asynctest.diagnostics.GradedFindings.Grade>> grades = new LinkedHashMap<>();
        Map<String, IssueSeverity> severities = new LinkedHashMap<>();
        Map<String, List<String>> messages = new LinkedHashMap<>();
        ExecutorShutdownDetector executors = pending.detector();
        if (executors != null) {
            ExecutorShutdownDetector.ExecutorShutdownReport report = executors.analyzeAfterTeardown();
            if (report.hasIssues()) {
                held(ExecutorShutdownDetector.class.getSimpleName(), report.toString(),
                        report.structuredViolations, null, reports, grades, severities, messages);
            }
        }
        ThreadLeakDetector threads = pending.threads();
        if (threads != null) {
            ThreadLeakDetector.ThreadLeakReport report = threads.analyzeAfterTeardown();
            if (report.hasIssues()) {
                held(ThreadLeakDetector.class.getSimpleName(), report.toString(),
                        report.structuredViolations, report.grades(), reports, grades, severities, messages);
            }
        }
        DaemonThreadHygieneDetector daemons = pending.daemons();
        if (daemons != null) {
            DaemonThreadHygieneDetector.Report report = daemons.analyzeAfterTeardown();
            if (report.hasIssues()) {
                held(DaemonThreadHygieneDetector.class.getSimpleName(), report.toString(),
                        report.structuredViolations, null, reports, grades, severities, messages);
            }
        }
        UnstructuredCoroutineLeakDetector coroutines = pending.coroutines();
        if (coroutines != null) {
            UnstructuredCoroutineLeakDetector.Report report = coroutines.analyzeAfterTeardown();
            if (report.hasIssues()) {
                held(UnstructuredCoroutineLeakDetector.class.getSimpleName(), report.toString(),
                        report.structuredViolations, null, reports, grades, severities, messages);
            }
        }
        if (reports.isEmpty()) {
            return false;
        }
        if (stage != HeldStage.FINAL) {
            for (Map.Entry<String, List<String>> e : messages.entrySet()) {
                List<se.deversity.asynctest.diagnostics.GradedFindings.Grade> staged = stageGrades(stage, e.getKey(),
                        reports.getOrDefault(e.getKey(), ""), grades.get(e.getKey()), e.getValue(),
                        severities.getOrDefault(e.getKey(), IssueSeverity.MEDIUM));
                if (staged != null) {
                    grades.put(e.getKey(), staged);
                }
            }
            reports.replaceAll((name, report) -> report + "\n" + stage.note);
        }
        RunReporter.reportAndGate(pending.config(), pending.testMethod(), reports, grades, severities,
                messages, pending.gate() && stage == HeldStage.FINAL);
        return true;
    }

    /**
     * {@return the grades one detector's held report carries at {@code stage}}, or {@code own}
     * unchanged. A judgement made while an {@code @AfterAll} is still to run is never gated, so it is
     * never what a baseline is recorded from: an ungraded detector's report there gets grades whose
     * summaries are the report lines that name its findings, the lines its final report, ungraded, is
     * fingerprinted by, so a baseline recorded from that report covers this one too (#2080, #2086).
     */
    static @Nullable List<se.deversity.asynctest.diagnostics.GradedFindings.Grade> stageGrades(HeldStage stage,
            String detector, String report, @Nullable List<se.deversity.asynctest.diagnostics.GradedFindings.Grade> own,
            List<String> messages, IssueSeverity severity) {
        return switch (stage) {
            case FINAL -> own;
            case BEFORE_AFTER_ALL -> lineGrades(report, own, messages, severity,
                    se.deversity.asynctest.diagnostics.TrustTier.PROMPT);
            case BEFORE_ENCLOSING_AFTER_ALL -> own != null ? own : lineGrades(report, null, messages, severity,
                    se.deversity.asynctest.diagnostics.DetectorTrust.tierOfDetector(detector));
        };
    }

    /**
     * The grades of a report made before {@code @AfterAll}: each finding at PROMPT. A graded
     * detector keeps its own summaries; an ungraded one gets the report line that names each
     * finding, the one equal to the message's first line (a message may go on to name its site), so a baseline recorded from the report after {@code @AfterAll}, which is fingerprinted
     * by its lines, covers the prompt as well (#2080).
     */
    static List<se.deversity.asynctest.diagnostics.GradedFindings.Grade> promptGrades(
            String report, @Nullable List<se.deversity.asynctest.diagnostics.GradedFindings.Grade> own,
            List<String> messages, IssueSeverity severity) {
        return lineGrades(report, own, messages, severity, se.deversity.asynctest.diagnostics.TrustTier.PROMPT);
    }

    /** {@link #promptGrades} at {@code tier} instead of PROMPT. */
    private static List<se.deversity.asynctest.diagnostics.GradedFindings.Grade> lineGrades(
            String report, @Nullable List<se.deversity.asynctest.diagnostics.GradedFindings.Grade> own,
            List<String> messages, IssueSeverity severity, se.deversity.asynctest.diagnostics.TrustTier tier) {
        if (own != null) {
            return own.stream().map(g -> new se.deversity.asynctest.diagnostics.GradedFindings.Grade(
                    g.severity(), tier, g.summary())).toList();
        }
        return messages.stream().map(m -> {
            String first = m.lines().findFirst().orElse(m).strip();
            String line = report.lines().map(String::strip).filter(l -> l.equals("- " + first) || l.equals(first))
                    .findFirst().orElse(first);
            return new se.deversity.asynctest.diagnostics.GradedFindings.Grade(severity, tier, line);
        }).toList();
    }

    /**
     * Adds one detector's held findings to the maps {@link RunReporter#reportAndGate} reads, as
     * {@code DetectorRegistry.ifIssue} adds a run's: the most severe structured finding is the
     * report's severity (#1419), and grades are clamped to the detector's evidence cap.
     */
    private static void held(String name, String report, List<se.deversity.asynctest.report.Violation> findings,
                             @Nullable List<se.deversity.asynctest.diagnostics.GradedFindings.Grade> graded,
                             Map<String, String> reports,
                             Map<String, List<se.deversity.asynctest.diagnostics.GradedFindings.Grade>> grades,
                             Map<String, IssueSeverity> severities, Map<String, List<String>> messages) {
        reports.put(name, "\n" + report);
        if (graded != null) {
            grades.put(name, se.deversity.asynctest.diagnostics.DetectorTrust.clampToCap(name, graded));
        }
        severities.put(name, findings.stream().map(se.deversity.asynctest.report.Violation::severity)
                .min(java.util.Comparator.naturalOrder()).orElse(IssueSeverity.MEDIUM));
        messages.put(name, findings.stream().map(se.deversity.asynctest.report.Violation::message).toList());
    }

    /**
     * Abstraction over CyclicBarrier and SpinContentionBarrier.
     * Lets {@link RoundRunner} stay barrier-implementation-agnostic.
     *
     * <p>Declares the union of checked exceptions from both implementations:
     * {@link InterruptedException} (both), {@link BrokenBarrierException}
     * (CyclicBarrier only — SpinContentionBarrier never throws it) and
     * {@link TimeoutException} (the CyclicBarrier path only — see
     * {@link #createBarrier}; SpinContentionBarrier has no timed {@code await}
     * overload, so that path never throws it, but the interface must still declare it
     * for the CyclicBarrier lambda to type-check).
     */
    @FunctionalInterface
    interface ContentionBarrier {
        void arrive() throws InterruptedException, BrokenBarrierException, TimeoutException;
    }

    /**
     * Test seam (#1507): the barrier the rounds of a run started on this thread are built with,
     * given the round's worker count, or nothing for {@link #createBarrier}'s. A thread-local, so a
     * test that sets it changes only its own run, whatever runs beside it.
     */
    static final ThreadLocal<java.util.function.IntFunction<ContentionBarrier>> BARRIER_FOR_TEST =
            new ThreadLocal<>();

    /**
     * Creates a {@link ContentionBarrier} for {@code threads} participants.
     *
     * <p>When the system property {@code async-test.spin-barrier.enabled} is {@code true},
     * a lock-free {@link SpinContentionBarrier} is used, releasing all threads within a
     * sub-microsecond window to maximise collision density. Otherwise the default
     * {@link CyclicBarrier} is used for compatibility with virtual-thread schedulers that
     * may not benefit from busy-spinning.
     *
     * <p>The {@link CyclicBarrier} path waits with {@code timeoutMs} (the full round
     * timeout — generous enough that a healthy round, where all {@code threads}
     * participants arrive promptly, never trips it) rather than the bare no-arg
     * {@code await()}. Without this, a worker that dies (or throws) before ever calling
     * {@code arrive()} — e.g. {@code AsyncTestContext.install} failing — leaves every
     * other worker parked at the barrier forever: {@code CyclicBarrier} has no way to
     * notice a party will never show up, so only the outer {@code latch.await} timeout
     * and the final {@code executor.shutdownNow()} would eventually reclaim them. With
     * the timed {@code await}, the first stranded peer to hit {@code timeoutMs} breaks
     * the barrier for all the others too (they each get {@link BrokenBarrierException}
     * immediately rather than waiting out their own timeout), so the round fails fast
     * instead of hanging silently. It fails as a timeout that says how many workers never got
     * past the barrier, not with the barrier's exceptions as worker failures (#1507).
     *
     * <p>{@link SpinContentionBarrier} has no timed {@code await} overload to mirror
     * this with (see its class Javadoc — it's a hand-tuned lock-free spin, not
     * something to graft a deadline onto here). Its periodic
     * {@link Thread#interrupted()} check still responds promptly to the
     * {@code Future.cancel(true)} calls {@link RoundRunner} makes for
     * the same scenario, so stranded spin-barrier workers are still reclaimed at the
     * round-timeout boundary rather than only at the final {@code shutdownNow()}.
     *
     * <p><strong>Virtual threads never spin:</strong> when {@code useVirtualThreads} is
     * {@code true} the spin-barrier property is ignored and the {@link CyclicBarrier}
     * path is used regardless. Neither {@link Thread#onSpinWait()} nor
     * {@link Thread#interrupted()} is a virtual-thread scheduling point, so a spinning
     * virtual thread occupies its carrier until it exits the loop on its own. With more
     * participants than carrier threads (the default carrier count is the core count,
     * and stress mode configures hundreds of participants), the first {@code carriers}
     * arrivals spin on every carrier while the remaining participants can never mount to
     * arrive — a livelock that burns the whole round timeout and reports a spurious
     * "Invocation round timed out" with zero detector activity, on every round.
     */
    private static ContentionBarrier createBarrier(int threads, long timeoutMs,
                                                   boolean useVirtualThreads) {
        if (!useVirtualThreads && Boolean.getBoolean("async-test.spin-barrier.enabled")) {
            SpinContentionBarrier spin = new SpinContentionBarrier(threads);
            return spin::await;
        }
        CyclicBarrier cyclic = new CyclicBarrier(threads);
        return () -> cyclic.await(timeoutMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Runs one test's rounds. Each round submits {@code threads} workers that meet at a start
     * barrier, run the body once under the run's {@link AsyncTestContext}, and count down a latch
     * the runner thread waits on for the round's budget.
     *
     * <p>Holds what stays the same for every round of one {@link #execute} call; what one round's
     * workers share lives in a {@link Round}. Every field is final and set before the first
     * submission, which publishes it to the workers.
     */
    private static final class RoundRunner {
        private final ReflectiveInvocationContext<Method> context;
        private final Method method;
        private final int threads;
        private final ExecutorService executor;
        private final Phase1DetectorSet phase1;
        private final AsyncTestContext phase2Context;
        private final boolean useVirtualThreads;
        private final @Nullable Set<Long> workerThreadIds;
        private final @Nullable SerialBodies serial;
        /** The last round's {@link Round#inBody}; only the runner's thread reads or replaces it. */
        private Set<Thread> inBody = Set.of();

        RoundRunner(ReflectiveInvocationContext<Method> context, Method method, int threads,
                    ExecutorService executor, Phase1DetectorSet phase1, AsyncTestContext phase2Context,
                    boolean useVirtualThreads, @Nullable Set<Long> workerThreadIds,
                    @Nullable SerialBodies serial) {
            this.context = context;
            this.method = method;
            this.threads = threads;
            this.executor = executor;
            this.phase1 = phase1;
            this.phase2Context = phase2Context;
            this.useVirtualThreads = useVirtualThreads;
            this.workerThreadIds = workerThreadIds;
            this.serial = serial;
        }

        /**
         * Runs one round and returns once every worker has finished without failing.
         *
         * @param roundTimeoutMs what is left of the run's budget for this round
         * @param schedule       the round's controlled schedule, or {@code null} for the OS's
         * @param perturbation   the round's pauses ({@code perturb = true}), or {@code null}
         * @param interrupts     the round's interrupt ({@code injectInterrupts = true}), or {@code null}
         * @throws RoundTimeoutError when a worker is still running at the deadline, with the
         *                           failures of the workers that did finish attached as suppressed
         * @throws AssertionError    the workers' failures combined, when any failed
         */
        void run(long roundTimeoutMs, @Nullable ControlledSchedule schedule, @Nullable Perturbation perturbation,
                 InterruptInjection.@Nullable RoundInjection interrupts) throws InterruptedException {
            java.util.function.IntFunction<ContentionBarrier> forTest = BARRIER_FOR_TEST.get();
            ContentionBarrier barrier = forTest != null ? forTest.apply(threads)
                    : createBarrier(threads, roundTimeoutMs, useVirtualThreads);
            Round round = new Round(barrier, threads, roundTimeoutMs, schedule, perturbation, interrupts,
                    context.getTarget().orElse(null), context.getArguments().toArray());
            inBody = round.inBody;
            // Futures are retained (not ignored) so a round timeout can cancel(true) any worker
            // still stuck, instead of leaving it to linger until execute()'s outer
            // executor.shutdownNow(). Worker completion itself is tracked by the round's latch;
            // exceptions are caught inside the worker into the round's failures.
            List<Future<?>> workers = new ArrayList<>(threads);
            for (int t = 0; t < threads; t++) {
                // The one identity a worker keeps across rounds when its thread does not (#693).
                final int workerSlot = t;
                workers.add(executor.submit(() -> runWorker(workerSlot, round)));
            }
            awaitWorkers(round, workers);
        }

        /** {@return the workers of the last round that have not left the body}; empty after a round that finished */
        Set<Thread> stillInBody() {
            return inBody;
        }

        /**
         * One worker's turn in a round, on the worker's own thread.
         *
         * <p>{@code latch.countDown()} must always run, whatever fails in install, the body or
         * uninstall. Without that guarantee the runner blocks on {@code latch.await()} until the
         * round times out, turning any bug in worker cleanup into a fake "deadlock detected" report.
         */
        private void runWorker(int workerSlot, Round round) {
            // Join the set the telemetry bridge filters on, so accesses this worker makes are
            // attributed to this run. Done first: a failure below still leaves the id registered,
            // which only ever means one extra id in a set that dies with the run.
            if (workerThreadIds != null) {
                workerThreadIds.add(Thread.currentThread().threadId());
            }
            boolean installed = false;
            try {
                AsyncTestContext.install(phase2Context, workerSlot);
                installed = true;
                runBodyOnce(workerSlot, round);
            } catch (Throwable notRun) { // install failed, or recording a body failure did
                round.failures.add(notRun);
            } finally {
                // Symmetry rule (CLAUDE.md): only uninstall if install succeeded. Each cleanup step
                // is independently guarded so one failure can't suppress the next.
                if (installed) {
                    try {
                        AsyncTestContext.uninstall();
                    } catch (Throwable uninstallErr) {
                        round.failures.add(uninstallErr);
                    }
                }
                round.latch.countDown();
            }
        }

        /**
         * Meets the round's other workers at the start barrier, then runs the body once.
         *
         * <p>A failure is recorded, not thrown, and releases the peers waiting at the round's
         * rendezvous, and any still on their way: a worker that failed will never reach it, and they
         * would otherwise wait out the round and report a timeout that hides this failure.
         */
        private void runBodyOnce(int workerSlot, Round round) {
            try {
                try {
                    round.barrier.arrive();
                } catch (TimeoutException | BrokenBarrierException atBarrier) {
                    // The round's budget ran out at its start barrier, on this worker's wait or on a
                    // peer's that broke it: the round timed out, and the barrier's exceptions are
                    // the runner's own, not the test's failures (#1507). No body ran here.
                    round.expiredAtBarrier.set(true);
                    return;
                }
                round.pastBarrier.incrementAndGet();
                if (serial == null) {
                    failed(round, runPastBarrier(workerSlot, round));
                    return;
                }
                try {
                    serial.enter(); // past the barrier, so a round still starts with every worker there (#1708)
                } catch (InterruptedException whileWaiting) {
                    if (round.timedOut) {
                        return; // the runner's own cancel, not a failure of the test: no body ran here
                    }
                    throw whileWaiting;
                }
                try {
                    if (!round.timedOut) {
                        failed(round, runPastBarrier(workerSlot, round));
                    }
                } finally {
                    serial.leave();
                }
            } catch (Throwable ex) {
                failed(round, ex);
            }
        }

        /** Records what a body threw, {@code null} for nothing, and releases the peers that would wait for it. */
        private void failed(Round round, @Nullable Throwable thrown) {
            if (thrown != null) {
                round.failures.add(unwrap(thrown));
                phase2Context.breakRendezvous();
            }
        }

        /**
         * The part of {@link #runBodyOnce} after the start barrier: the body, and what is set up around it.
         *
         * @return what the body failed with, or {@code null}
         */
        private @Nullable Throwable runPastBarrier(int workerSlot, Round round) {
            // After the barrier, so every worker joins the schedule; left in a finally, so a
            // body that throws hands the round on and clears the thread's slot before a pooled
            // thread runs the next round.
            if (round.schedule != null) {
                round.schedule.enter(workerSlot);
            }
            if (round.perturbation != null) {
                round.perturbation.enter(workerSlot);
            }
            if (phase1.livelock != null) {
                phase1.livelock.workerEnteredBody(Thread.currentThread());
            }
            round.inBody.add(Thread.currentThread());
            long bodyStart = System.nanoTime();
            if (round.interrupts != null) {
                round.interrupts.enter(workerSlot, bodyStart);
            }
            @Nullable Throwable thrown = null;
            try {
                invokeBody(round);
            } catch (Throwable bodyFailure) { // NOPMD - judged below, then returned to the caller that records it
                thrown = bodyFailure;
            }
            boolean bodyThrew = thrown != null;
            try {
                // First, so the injector stops before the body's cleanup can wait on anything.
                if (round.interrupts != null) {
                    thrown = round.interrupts.leave(workerSlot, bodyStart, thrown == null ? null : unwrap(thrown));
                }
            } finally {
                if (round.perturbation != null) {
                    round.perturbation.leave();
                }
                round.inBody.remove(Thread.currentThread());
                if (phase1.livelock != null) {
                    phase1.livelock.workerLeftBody(Thread.currentThread());
                }
                if (round.schedule != null) {
                    round.schedule.leave();
                }
            }
            if (thrown == null && round.interrupts != null && bodyThrew) {
                // An interrupt the body passed on by throwing ended it before any later
                // rendezvous: release the peers rather than let them wait out the round.
                phase2Context.breakRendezvous();
            }
            return thrown;
        }

        /**
         * Invokes the body, and when it returns a {@link CompletionStage}, waits for the stage
         * too.
         *
         * <p>Without the wait an async body would "succeed" the instant {@code invoke()} returned,
         * long before the async work finished, which defeats the point of stress-testing async
         * code.
         */
        private void invokeBody(Round round)
                throws ReflectiveOperationException, InterruptedException, ExecutionException, TimeoutException {
            Object result = method.invoke(round.target, round.args);
            if (result instanceof CompletionStage<?> stage) {
                stage.toCompletableFuture()
                     .get(round.timeoutMs, TimeUnit.MILLISECONDS);
            }
        }

        /** Waits for the round's workers, and throws what the round ends with when it failed. */
        private void awaitWorkers(Round round, List<Future<?>> workers) throws InterruptedException {
            boolean completed = round.latch.await(round.timeoutMs, TimeUnit.MILLISECONDS);
            // An assertion that failed on a thread a worker started is this round's failure (#1253): a
            // body that joined the thread has seen it die, and the death was recorded before that.
            round.failures.addAll(phase2Context.takeBodyThreadAssertions());
            // A round whose start barrier ran out is a timeout even when every worker finished
            // before this wait began, which they do once the barrier breaks (#1507).
            if (!completed || round.expiredAtBarrier.get()) {
                throw timedOut(round, workers);
            }
            if (!round.failures.isEmpty()) {
                // A round whose every failure is a failed assumption aborts, as a @Test does (#1578).
                TestAbortedException aborted = abortedOnly(round.failures);
                if (aborted != null) {
                    throw aborted;
                }
                throw buildMultiFailureError(round.failures);
            }
        }

        /**
         * Stops a round that outlived its budget and {@return the error that says how far it got}
         *
         * <p>Interrupts any worker still stuck (blocked on a now-broken barrier, or never reached
         * it) instead of leaving it to run until {@code execute()}'s outer
         * {@code executor.shutdownNow()}. {@code cancel(true)} on a finished future is a documented
         * no-op, so this is safe however many workers are still outstanding.
         */
        private AssertionError timedOut(Round round, List<Future<?>> workers) {
            // Read before the cancels below: a cancelled worker counts the latch down too, and
            // read after them a hung round reported "2/2 threads completed" (#1386).
            int finished = threads - (int) round.latch.getCount();
            int passedBarrier = round.pastBarrier.get();
            // Say so before interrupting: a body that catches this interrupt and records it has
            // not left its work on its own, and a detector must not read it as though it had (#598).
            phase2Context.markRoundTimedOut();
            // Before the interrupts, so what is sampled is what the bodies were doing.
            boolean workersParked = everyWorkerParked(round.inBody);
            if (phase1.livelock != null) {
                phase1.livelock.roundTimedOut();
            }
            round.timedOut = true;
            for (Future<?> worker : workers) {
                worker.cancel(true);
            }
            AssertionError roundTimeout = new RoundTimeoutError(
                    roundTimeoutMessage(threads, finished, passedBarrier, round.timeoutMs)
                            + attachedFailures(round.failures.size()), workersParked);
            // The workers that DID finish often carry the diagnosis: a worker that threw before
            // the barrier is the most common reason its peers never arrived, and throwing without
            // them reported only a thread count. The failures list is copy-on-write, so cancelled
            // workers appending concurrently race harmlessly against this snapshot iteration.
            for (Throwable failure : round.failures) {
                roundTimeout.addSuppressed(failure);
            }
            return roundTimeout;
        }
    }

    /**
     * What one round's workers share: the barrier that releases them together, the latch the
     * runner thread waits on, the failures they record, and what the runner reads if the round
     * times out.
     *
     * <p>Built on the runner thread before the first submission, which publishes it to the
     * workers; they touch only its concurrent members.
     */
    private static final class Round {
        final ContentionBarrier barrier;
        final long timeoutMs;
        final @Nullable ControlledSchedule schedule;
        final @Nullable Perturbation perturbation;
        final InterruptInjection.@Nullable RoundInjection interrupts;
        final @Nullable Object target;
        final Object[] args;
        final List<Throwable> failures = new CopyOnWriteArrayList<>();
        final CountDownLatch latch;
        /**
         * Workers that got past the start barrier, so a timed-out round can say whether any never
         * reached the body rather than guessing (#1386).
         */
        final AtomicInteger pastBarrier = new AtomicInteger();
        /** Whether a worker's start-barrier wait ran out or found it broken: a timeout (#1507). */
        final java.util.concurrent.atomic.AtomicBoolean expiredAtBarrier =
                new java.util.concurrent.atomic.AtomicBoolean();
        /** Set before the workers are cancelled, so one still waiting for its turn starts no body (#1708). */
        volatile boolean timedOut;
        /** The workers inside the body right now, sampled if the round runs out (#1393). */
        final Set<Thread> inBody = ConcurrentHashMap.newKeySet();

        Round(ContentionBarrier barrier, int threads, long timeoutMs, @Nullable ControlledSchedule schedule,
              @Nullable Perturbation perturbation, InterruptInjection.@Nullable RoundInjection interrupts,
              @Nullable Object target, Object[] args) {
            this.barrier = barrier;
            this.latch = new CountDownLatch(threads);
            this.timeoutMs = timeoutMs;
            this.schedule = schedule;
            this.perturbation = perturbation;
            this.interrupts = interrupts;
            this.target = target;
            this.args = args;
        }
    }

    /**
     * The longest a run waits, in total, for the threads its body started and left running before
     * its last check (#1379). A body that leaves a thread running on purpose pays this once per
     * run; one that joins its threads, or starts none, pays nothing.
     */
    static final long STARTED_THREAD_GRACE_MS = 100;

    /**
     * Joins {@code started} until each has ended or {@link #STARTED_THREAD_GRACE_MS} has passed
     * across all of them. A thread's uncaught-exception handler runs before it ends, so a death
     * inside the window has been recorded when this returns.
     */
    static void joinBriefly(List<Thread> started) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STARTED_THREAD_GRACE_MS);
        for (Thread thread : started) {
            long leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (leftMs <= 0) {
                return;
            }
            try {
                thread.join(leftMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** How many times, and how far apart, a timed-out round's workers are sampled (#1393). */
    private static final int PARKED_SAMPLES = 5;
    private static final long PARKED_SAMPLE_GAP_MS = 10;

    /**
     * {@return whether every worker still in the body was BLOCKED or WAITING, with no timeout, in
     * each of a few samples} That is a round that will not finish however much budget it gets,
     * which the arithmetic on the budget cannot tell from one that simply ran out (#1393). A
     * worker sleeping or in a timed wait is TIMED_WAITING and still going somewhere, so it keeps
     * the verdict to the budget, and so does a round with no worker left in the body.
     */
    static boolean everyWorkerParked(Set<Thread> inBody) {
        if (inBody.isEmpty()) {
            return false;
        }
        for (int sample = 0; sample < PARKED_SAMPLES; sample++) {
            for (Thread worker : inBody) {
                Thread.State state = worker.getState();
                if (state != Thread.State.BLOCKED && state != Thread.State.WAITING
                        && state != Thread.State.TERMINATED) {
                    return false;
                }
            }
            try {
                Thread.sleep(PARKED_SAMPLE_GAP_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return !inBody.isEmpty();
    }

    /**
     * {@return what a timed-out round says about itself (#1386)}
     *
     * <p>The broken-barrier hint is given only when a worker never got past the barrier: every
     * hang the hint used to accompany had its workers inside the body. A round whose workers all
     * finished in the moment between its deadline and the count being read says that, instead of
     * "2/2 threads completed" beside a hint that one may be stuck.
     *
     * @param threads        the round's workers
     * @param finished       how many had finished when the deadline passed
     * @param passedBarrier  how many had got past the start barrier
     * @param roundTimeoutMs the time the round was given
     */
    static String roundTimeoutMessage(int threads, int finished, int passedBarrier, long roundTimeoutMs) {
        int heldAtBarrier = threads - passedBarrier;
        if (finished >= threads && heldAtBarrier <= 0) {
            return "Invocation round timed out after " + roundTimeoutMs + "ms, though all " + threads
                    + " workers finished just after it ran out.";
        }
        return "Invocation round timed out: " + finished + "/" + threads + " threads completed within "
                + roundTimeoutMs + "ms."
                + (heldAtBarrier > 0 ? " " + heldAtBarrier + " worker(s) never got past the start barrier "
                        + "(a worker that failed before it, or a broken barrier)." : "");
    }

    /** {@return the note that a timed-out round's worker failures ride along as suppressed, or ""} */
    static String attachedFailures(int failureCount) {
        return failureCount == 0 ? ""
                : " " + failureCount + " worker failure(s) from this round are attached as suppressed.";
    }

    /**
     * How far a run got before its budget ran out, which decides what its timeout says (#1386).
     *
     * <p>{@code timeoutMs} is the budget for the whole run. A correct body that makes steady
     * progress and outgrows it is not a deadlock, and saying so sent readers looking for a hang
     * that was not there. A round that had well over the time earlier rounds took, and still did
     * not finish, is.
     *
     * @param roundsCompleted   rounds that finished before the one that ran out
     * @param invocations       rounds the run asked for
     * @param lastRoundBudgetMs what was left of the budget when the last round started, zero or
     *                          less when it ran out between rounds
     */
    record RunProgress(int roundsCompleted, int invocations, long lastRoundBudgetMs,
                       boolean workersParked) {

        /** A round with less than this many average rounds' worth of budget left ran out, not hung. */
        private static final int ROOMY_ROUNDS = 4;

        RunProgress(int roundsCompleted, int invocations, long lastRoundBudgetMs) {
            this(roundsCompleted, invocations, lastRoundBudgetMs, false);
        }

        /** {@return this progress, for a round whose unfinished workers were all parked (#1393)} */
        RunProgress withWorkersParked() {
            return new RunProgress(roundsCompleted, invocations, lastRoundBudgetMs, true);
        }

        /** {@return the first sentence of the run's timeout} */
        String headline(long timeoutMs) {
            String done = roundsCompleted + " of " + invocations + " rounds completed";
            if (workersParked) {
                // Evidence beats the arithmetic: the round would not have finished with more budget.
                return "Test timed out after " + timeoutMs + "ms. Possible deadlock, starvation, or visibility issue. "
                        + done + "; every worker still in the body was blocked or waiting with no timeout.";
            }
            if (budgetRanOut(timeoutMs)) {
                return ranOutOfBudget(timeoutMs, done);
            }
            return "Test timed out after " + timeoutMs + "ms. Possible deadlock, starvation, or visibility issue. "
                    + done + ".";
        }

        private String ranOutOfBudget(long timeoutMs, String done) {
            long spentMs = timeoutMs - Math.max(lastRoundBudgetMs, 0);
            return "Test timed out after " + timeoutMs + "ms: the budget ran out while the run was making progress, "
                    + done + " in " + spentMs + " ms"
                    + (lastRoundBudgetMs > 0 ? " and the next had " + lastRoundBudgetMs + " ms left" : "")
                    + ". timeoutMs covers the whole run, not one round: raise it or lower invocations. A round"
                    + " that hangs looks the same when little budget is left, so if raising it does not help,"
                    + " look for a hang.";
        }

        private boolean budgetRanOut(long timeoutMs) {
            if (lastRoundBudgetMs <= 0) {
                return true;
            }
            if (roundsCompleted == 0) {
                return false;
            }
            long averageRoundMs = (timeoutMs - lastRoundBudgetMs) / roundsCompleted;
            return lastRoundBudgetMs < ROOMY_ROUNDS * averageRoundMs;
        }
    }

    /**
     * {@return the first failure when every one is a failed assumption, or {@code null}} (#1578)
     *
     * <p>Thrown unwrapped, it reaches JUnit as the abort it is, and the test is reported skipped
     * rather than failed. A round that mixes an abort with any other failure stays a failure.
     */
    private static @Nullable TestAbortedException abortedOnly(List<Throwable> failures) {
        for (Throwable failure : failures) {
            if (!(failure instanceof TestAbortedException)) {
                return null;
            }
        }
        return failures.isEmpty() ? null : (TestAbortedException) failures.get(0);
    }

    private static AssertionError buildMultiFailureError(List<Throwable> failures) {
        if (failures.size() == 1) {
            Throwable single = failures.get(0);
            if (single instanceof AssertionError ae) return ae;
            AssertionError ae = new AssertionError(single.getMessage());
            ae.initCause(single);
            return ae;
        }
        // N threads hitting one defect produce N identical failures. Listing each one buries
        // the failures that differ — and those are the ones worth reading — so identical
        // failures are collapsed to one line with a count, in first-seen order.
        Map<String, List<Throwable>> distinct = new LinkedHashMap<>();
        for (Throwable t : failures) {
            distinct.computeIfAbsent(t.getClass().getName() + ": " + t.getMessage(),
                    k -> new ArrayList<>()).add(t);
        }

        StringBuilder sb = new StringBuilder();
        sb.append(failures.size()).append(" concurrent thread(s) failed");
        if (distinct.size() < failures.size()) {
            sb.append(" (").append(distinct.size()).append(" distinct)");
        }
        sb.append(":\n");
        int index = 0;
        for (List<Throwable> group : distinct.values()) {
            Throwable t = group.get(0);
            index++;
            sb.append("  [").append(index).append("] ")
              .append(t.getClass().getSimpleName()).append(": ")
              .append(t.getMessage());
            if (group.size() > 1) {
                sb.append(" (x").append(group.size()).append(')');
            }
            sb.append('\n');
        }

        AssertionError combined = new AssertionError(sb.toString().trim());
        // One representative per distinct failure: the first is the cause, the rest are
        // suppressed. Attaching all N would repeat the same stack trace N times.
        Iterator<List<Throwable>> groups = distinct.values().iterator();
        combined.initCause(groups.next().get(0));
        while (groups.hasNext()) {
            combined.addSuppressed(groups.next().get(0));
        }
        return combined;
    }

    private static Throwable unwrap(Throwable t) {
        if (t instanceof InvocationTargetException && t.getCause() != null) {
            return t.getCause();
        }
        // CompletableFuture.get(...) wraps async-body failures in ExecutionException.
        // Strip that layer so user assertions surface intact.
        if (t instanceof ExecutionException && t.getCause() != null) {
            return t.getCause();
        }
        return t;
    }

    private static long remainingMillis(long deadlineNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    }

    /** {@return {@code progress}, marked parked when the round that ran out found its workers so (#1393)} */
    private static RunProgress progressAfter(AssertionError timeout, RunProgress progress) {
        return timeout instanceof RoundTimeoutError round && round.workersParked
                ? progress.withWorkersParked() : progress;
    }

    /**
     * True only for the runner's own timeout marker, {@link RoundTimeoutError}.
     *
     * <p>Deliberately a type check, not message sniffing: the previous implementation
     * matched any {@link AssertionError} whose message contained "timed out", which
     * misclassified a <em>user's</em> assertion failure that happened to mention those
     * words — the failure was rewrapped as "Test timed out after …", the replay-seed
     * line was never printed, and listeners received {@code onTimeout} instead of
     * {@code onTestFailed}.
     */
    private static boolean isTimeoutLike(AssertionError e) {
        return e instanceof RoundTimeoutError;
    }

    /**
     * Marker type for timeouts raised by the runner itself (a round that did not finish
     * within its budget, or the overall deadline expiring between rounds). The
     * {@code catch (AssertionError)} block in {@link #execute} routes on this type — see
     * {@link #isTimeoutLike} — so user assertion failures can never be mistaken for
     * harness timeouts, whatever their message says. Extends {@link AssertionError}, so
     * user-facing behavior ({@code assertThrows(AssertionError.class, …)}, JUnit
     * reporting) is unchanged.
     */
    // The PMD suppression is deliberate: this type MUST be an AssertionError so JUnit
    // reports it as a test failure and existing assertThrows(AssertionError.class, ...)
    // callers keep passing — the runner threw bare AssertionError for timeouts before this
    // type existed. It is a marker for routing, not a new error category.
    @SuppressWarnings("PMD.DoNotExtendJavaLangError")
    static final class RoundTimeoutError extends AssertionError {
        private static final long serialVersionUID = 1L;

        /** Whether the round's unfinished workers were all parked when it ran out (#1393). */
        final boolean workersParked;

        RoundTimeoutError(String message) {
            this(message, false);
        }

        RoundTimeoutError(String message, boolean workersParked) {
            super(message);
            this.workersParked = workersParked;
        }
    }

    /**
     * Brings the round's workers to rest before detector state is read for reporting.
     *
     * <p>{@code shutdownNow()} interrupts anything still running (idempotent — the
     * {@code finally} block in {@link #execute} calls it again harmlessly), and the
     * bounded wait gives cancelled workers time to unwind out of the test body, the
     * {@code AsyncTestContext.uninstall()} call before
     * analysis reads the detectors they were writing to. The bound defaults to 2s and is
     * tunable via {@code -Dasync-test.quiesce.grace.ms} for suites whose code unwinds
     * slowly after cancellation. A worker stuck in uninterruptible user code can outlive
     * any grace period — threads cannot be killed — in which case analysis proceeds
     * anyway (the detectors' own snapshotting plus {@code ifIssue} containment degrade
     * that to a partial report rather than a crash; {@code DetectorAnalysisUnderConcurrentWritesTest}
     * pins that no built detector's analysis throws while two threads still record into it,
     * #1150), and the WARNs below say so, with
     * the surviving workers' stacks, instead of letting the report silently lie.
     *
     * <p>Such a worker stays inside its own run when it finally unwinds: {@link #execute} builds
     * a fresh executor per run, so no thread serves two runs, and the context state is per
     * thread, so its late detector writes reach only its own finished run and its
     * {@code uninstall()} clears only its own thread (#1145,
     * {@code ConcurrencyRunnerTest.orphanedWorker_cannotReachTheNextRunsContext}). Sharing an
     * executor across runs would break that.
     */
    private static void quiesceWorkers(ExecutorService executor, Method testMethod,
                                       Set<Thread> liveWorkers) {
        executor.shutdownNow();
        long graceMs = resolveQuiesceGraceMillis();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(graceMs);
        try {
            // The executor's answer alone is not enough on JDK 21: its virtual-thread executor
            // stops counting a worker once the round cancels the worker's task, while the thread
            // runs on, so awaitTermination returned at once and analysis read detector state a
            // stuck worker was still writing (#1840). The run's own list waits for the threads.
            if (!executor.awaitTermination(graceMs, TimeUnit.MILLISECONDS)
                    || !allEnded(liveWorkers, deadline)) {
                log.warn("runner.quiesce.incomplete test={} graceMs={} "
                        + "hint=\"a worker is still running (likely uninterruptible user "
                        + "code); detector reports below may be missing its last accesses; "
                        + "raise -D{} if the code just unwinds slowly\"",
                    displayNameOf(testMethod), graceMs, QUIESCE_GRACE_PROPERTY);
                logSurvivingWorkerStacks(liveWorkers);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** {@return whether every thread in {@code workers} ended before {@code deadline}, a nanoTime} */
    private static boolean allEnded(Set<Thread> workers, long deadline) throws InterruptedException {
        for (Thread worker : workers) {
            long remaining = deadline - System.nanoTime();
            if (remaining > 0) {
                worker.join(java.time.Duration.ofNanos(remaining));
            }
            if (worker.isAlive()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Internal: {@return how long a run whose workers are stuck takes, at most, to unwind them after
     * its test was abandoned}: the two quiesce graces and the executor shutdown wait. The JUnit
     * extension waits this long for the held teardown judgement of a run a fired
     * {@code SEPARATE_THREAD} timeout left behind (#2089). Not part of the stable public API.
     *
     * @since 1.15.2
     */
    @org.apiguardian.api.API(status = org.apiguardian.api.API.Status.INTERNAL, since = "1.15.2")
    public static long unwindBoundMillis() {
        return 2 * resolveQuiesceGraceMillis() + TimeUnit.SECONDS.toMillis(1);
    }

    /**
     * Resolves the quiesce grace from {@code -Dasync-test.quiesce.grace.ms}, defaulting to
     * {@value #DEFAULT_QUIESCE_GRACE_MS}ms. Parsing is defensive — a missing, blank,
     * non-numeric or negative value falls back to the default rather than throwing.
     */
    private static long resolveQuiesceGraceMillis() {
        String raw = System.getProperty(QUIESCE_GRACE_PROPERTY);
        if (raw == null || raw.isBlank()) {
            return DEFAULT_QUIESCE_GRACE_MS;
        }
        try {
            long parsed = Long.parseLong(raw.trim());
            return parsed >= 0 ? parsed : DEFAULT_QUIESCE_GRACE_MS;
        } catch (NumberFormatException e) {
            return DEFAULT_QUIESCE_GRACE_MS;
        }
    }

    /**
     * WARN-logs the stack of each of this run's workers that is still alive, so the user sees
     * <em>where</em> the stuck worker is, not just that one exists.
     *
     * <p>The workers come from the run's own list, not from {@link Thread#getAllStackTraces()}:
     * that leaves out virtual threads, so a stuck worker on the default virtual executor showed
     * no stack anywhere, while {@link Thread#getStackTrace()} on the thread itself works for both
     * kinds (#1840). The list also keeps out the workers of another run going on at the same time.
     */
    private static void logSurvivingWorkerStacks(Set<Thread> liveWorkers) {
        for (Thread thread : liveWorkers) {
            if (!thread.isAlive()) {
                continue;
            }
            log.warn("runner.quiesce.stuck-worker thread={} state={}{}",
                thread.getName(), thread.getState(), stuckFrames(thread.getStackTrace()));
        }
    }

    /**
     * {@return the top of a stuck worker's stack, one {@code at} line per frame}
     *
     * <p>Twelve frames, or more when the first twelve are all the JDK's: then up to the first frame
     * outside it and three after. A virtual worker waking another thread sits under a dozen
     * {@code ForkJoinPool} and {@code VirtualThread} frames, and the frame that says where the run
     * hung is the body's, below them (#1840).
     */
    static String stuckFrames(StackTraceElement[] stack) {
        int end = Math.min(stack.length, STUCK_FRAMES);
        for (int i = 0; i < stack.length; i++) {
            if (!isJdkFrame(stack[i])) {
                end = Math.max(end, Math.min(stack.length, i + 4));
                break;
            }
        }
        StringBuilder frames = new StringBuilder();
        for (int i = 0; i < end; i++) {
            frames.append("\n    at ").append(stack[i]);
        }
        return frames.toString();
    }

    /** How many frames of a stuck worker's stack are logged when its own code is among them. */
    private static final int STUCK_FRAMES = 12;

    private static boolean isJdkFrame(StackTraceElement frame) {
        String type = frame.getClassName();
        return type.startsWith("java.") || type.startsWith("javax.") || type.startsWith("jdk.")
            || type.startsWith("sun.") || type.startsWith("com.sun.");
    }

    /**
     * Names worker threads {@code async-test-worker-N}, N from {@link #WORKER_SEQUENCE} so a name
     * never repeats across runs, and makes platform workers daemon (virtual ones always are).
     *
     * <p><strong>Daemon is load-bearing.</strong> A worker blocked on a monitor cannot be
     * interrupted out of it - not by {@code shutdownNow}, not by anything - so a test body that
     * deadlocks leaves its workers alive for the life of the process. While these were the
     * non-daemon threads {@code Executors.defaultThreadFactory()} produces, that deadlock did not
     * merely fail one test: it held the whole JVM open, and this library must never be the reason
     * a host cannot exit.
     *
     * <p>Surefire hid it, because {@code reuseForks=false} gives every class its own fork and
     * kills it. PIT did not: it runs every class in one JVM and waits for that JVM to exit, so two
     * deadlocked workers stopped a mutation run for three hours at zero CPU (#479). Virtual
     * threads, which are the default, have always been daemon by construction - this makes the
     * platform path agree with the path almost every run already takes.
     *
     * <p>Nothing is lost by it. The runner quiesces its own workers with a bounded grace and
     * reports what is still stuck, so results are gathered before the test method returns; a
     * daemon worker that outlives the JVM is by definition one that was never going to finish.
     */
    private static java.util.concurrent.ThreadFactory namedWorkerFactory(
            java.util.concurrent.ThreadFactory base, Set<Thread> liveWorkers, Set<Thread> madeWorkers) {
        return runnable -> {
            Thread thread = base.newThread(() -> {
                try {
                    runnable.run();
                } finally {
                    liveWorkers.remove(Thread.currentThread());
                }
            });
            thread.setName(WORKER_THREAD_PREFIX + WORKER_SEQUENCE.getAndIncrement());
            thread.setDaemon(true);
            liveWorkers.add(thread);
            madeWorkers.add(thread);
            return thread;
        };
    }

    // ---- Per-invocation lifecycle helpers ----

    /** Stops the round's workers, waiting up to a second for them to end. */
    private static void shutDownWorkers(ExecutorService executor) {
        executor.shutdownNow();
        try {
            executor.awaitTermination(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Drains the telemetry ring into the run, then detaches the bridge, then says how many events
     * it could not attribute to a worker.
     *
     * <p>Drain, then detach, in that order: {@code close()} clears the callback, so anything still
     * sitting in the ring buffer at that point is discarded on the next drain.
     * {@code RunReporter.analyzeAndGate()} runs after the cleanup, so detaching before flushing threw away the
     * accesses from the last round of every passing test. Each step is guarded on its own, so a
     * failed flush still detaches.
     *
     * <p>The unattributed events are accesses from threads the body handed work to in a way the
     * agent does not see: a thread started in unwoven code, a task given to a
     * {@code ThreadPoolExecutor}'s {@code execute}. A woven start, submit, stage or other execute is
     * attributed (#745, #741). The bridge cannot attribute the rest to a round, so it drops them,
     * and a clean atomicity report then covers the workers and their woven hand-offs and nothing
     * else. Said at INFO, per test rather than once per JVM, because it is an observation about
     * this test's body and not a property of the configuration: the reader has to know which test
     * it applies to (#500).
     */
    private static void detachTelemetry(TelemetryBridge telemetryBridge, String testName) {
        try {
            TelemetryRegistry.flush();
        } catch (RuntimeException e) {
            log.warn("Telemetry flush failed: {}", e.toString(), e);
        }
        // An includes= entry that has woven nothing by the end of a run is most often a typo or a
        // stale package, and the run over the code it meant to name was silently clean (#2044).
        // Once per entry per JVM; "so far", since a package a later test loads is woven then. On
        // stderr beside the reports: a no-op logger hid it as a log event (#2066).
        String unmatched = RunReporter.unmatchedIncludesLine(testName, TelemetryRegistry.claimUnmatchedIncludes());
        if (!unmatched.isEmpty()) {
            System.err.println(unmatched);
        }
        try {
            telemetryBridge.close();
        } catch (RuntimeException e) {
            log.warn("Telemetry bridge detach failed: {}", e.toString(), e);
        }
        long unattributed = telemetryBridge.droppedNonWorkerEvents();
        if (unattributed > 0) {
            log.info("runner.telemetry.unattributed test={} events={} "
                    + "reason=\"the agent captured field accesses on threads that no "
                    + "worker started or handed a task through a woven call, so they "
                    + "belong to no round and carry no atomicity evidence\" "
                    + "hint=\"start threads with Thread.start or submit tasks to a JDK "
                    + "executor from the @AsyncTest workers, or set "
                    + "-Dasynctest.attributeUnownedThreads=true in a suite that runs "
                    + "serially, or read a clean atomicity report as covering the "
                    + "workers only\"",
                testName, unattributed);
        }
        long attributed = telemetryBridge.attributedUnownedEvents();
        if (attributed > 0) {
            log.info("runner.telemetry.unowned-attributed test={} events={} "
                    + "reason=\"asynctest.attributeUnownedThreads is set and no other @AsyncTest run "
                    + "overlapped this one, so agent events on threads no run owns were counted as this "
                    + "run's\" hint=\"a finding on them is a prompt: such a thread may be one an "
                    + "earlier test left running\"",
                testName, attributed);
        }
    }

    /**
     * Says, per test at INFO, how many array element accesses {@code arrays=true} did not record.
     *
     * <p>{@code arrays=true} records the first {@value TelemetryRegistry#MAX_TRACKED_ARRAY_INDEX}
     * elements of an array; an access past them is dropped, which can only hide a race (#1262).
     * Per test, like {@code runner.telemetry.unattributed}, because it is about this body; the
     * atomicity report carries the same count when it has findings to print.
     */
    private static void announceUntrackedArrayAccesses(long untrackedArrayAccesses, String testName) {
        if (untrackedArrayAccesses > 0) {
            log.info("runner.telemetry.arrays-untracked test={} accesses={} tracked={} "
                    + "reason=\"arrays=true records the first {} elements of an array, and "
                    + "these accesses were past them, so no race on those elements is reported\" "
                    + "hint=\"read a clean atomicity report as covering the first {} elements "
                    + "of each array only\"",
                testName, untrackedArrayAccesses, TelemetryRegistry.MAX_TRACKED_ARRAY_INDEX,
                TelemetryRegistry.MAX_TRACKED_ARRAY_INDEX, TelemetryRegistry.MAX_TRACKED_ARRAY_INDEX);
        }
    }

    /**
     * Says how many lock acquisitions this run's threads made while their lockset was full (#2065).
     * A thread's lockset keeps at most {@link HeldLocks#MAX_DEPTH} holds, nested, re-entered or never
     * seen released; an acquisition past that is dropped, so the accesses made under it look
     * unguarded and a race reported among them may be a lost guard.
     * Per test, like {@code runner.telemetry.arrays-untracked}, because it is about this body.
     */
    private static void announceLocksetOverflows(long dropped, String testName) {
        if (dropped > 0) {
            log.info("runner.telemetry.lockset-overflow test={} acquisitions={} max={} "
                    + "reason=\"a thread's lockset keeps {} holds (nested, re-entered or never seen released),"
                    + " and these acquisitions came past that, so accesses under them look unguarded\" "
                    + "hint=\"check a reported race among accesses under these locks against the code"
                    + " before trusting it\"",
                testName, dropped, HeldLocks.MAX_DEPTH, HeldLocks.MAX_DEPTH);
        }
    }

    /**
     * Says that a pool could not be asked whether an object was back when a use of it looked late, so
     * the use went unreported (#2211). Per test, like {@code runner.telemetry.arrays-untracked},
     * because it is about this body.
     */
    private static void announceUnreadablePool(@Nullable String pool, String testName) {
        if (pool != null) {
            log.info("runner.telemetry.pool-unreadable test={} pool={} "
                    + "reason=\"an object looked used after its return, and the pool could not say whether it"
                    + " was back, so POOLED_OBJECT_USE_AFTER_RETURN reports nothing from it\" "
                    + "hint=\"the pool's release keeps its objects in a way the library does not know, or its"
                    + " module is closed to it: record the lease through"
                    + " AsyncTestContext.pooledObjectUseAfterReturnDetector()\"",
                testName, pool);
        }
    }

    /**
     * Says that an object written or read right after a state was published held
     * {@code AtomicReference} fields the library could not open, so ATOMIC_NON_ATOMIC_UPDATE could
     * not tell whether it held the published state and judged none of its fields (#2100). Per
     * test, like {@code runner.telemetry.pool-unreadable}, because it is about this body.
     */
    private static void announceUnreadableAtomicHolder(@Nullable String holder, String testName) {
        if (holder != null) { // the class declaring the unreadable field, whose package is the one to open
            log.info("runner.telemetry.atomic-holder-unreadable test={} holder={} "
                    + "reason=\"its AtomicReference fields could not be opened, so ATOMIC_NON_ATOMIC_UPDATE"
                    + " cannot see whether it holds a state published by compareAndSet, and judges none of its"
                    + " fields\" "
                    + "hint=\"its module does not open the package to the library: add 'opens <package> to"
                    + " se.deversity.asynctest' or --add-opens <module>/<package>=ALL-UNNAMED for the test run\"",
                testName, holder);
        }
    }

    /**
     * Ends the run's JFR pinning recording and says what it saw that is not this run's finding.
     *
     * <p>Usually already closed by the analysis on a reporting path; {@code close()} is idempotent,
     * and this call is the one that guarantees the recording ends with the run. The unattributed
     * count is said per test at INFO because it is about this body: JFR reports every virtual
     * thread in the JVM, so the count also holds pins of another test running in parallel, which
     * is why they are not attributed. The rest are DEBUG diagnostics of the feed itself.
     */
    private static void closePinningStream(JfrPinningStream pinningStream, String testName) {
        pinningStream.close();
        long unattributedPins = pinningStream.unattributedEvents();
        if (unattributedPins > 0) {
            log.info("runner.pinning.unattributed test={} events={} "
                    + "reason=\"the JVM reported virtual-thread pins on threads that are not "
                    + "this run's workers or threads they started through woven code: "
                    + "threads started in code the agent does not weave, or a test running in "
                    + "parallel, so they are not this run's findings\" "
                    + "hint=\"attach the agent with collections=true so threads the body "
                    + "starts are attributed, or pin in the @AsyncTest workers themselves\"",
                testName, unattributedPins);
        }
        // A pin inside the agent's transformer, on a class the body defined (#984).
        if (pinningStream.instrumentationEvents() > 0) {
            log.debug("runner.pinning.instrumentation test={} events={}",
                testName, pinningStream.instrumentationEvents());
        }
        // A JDK lock the JVM contended on while it loaded or initialized a class (#1028).
        if (pinningStream.criticalSectionEvents() > 0) {
            log.debug("runner.pinning.critical-section test={} events={}",
                testName, pinningStream.criticalSectionEvents());
        }
        // A JDK lock contended under the JVM's own upcall, call-site linkage (#1248).
        if (pinningStream.vmUpcallEvents() > 0) {
            log.debug("runner.pinning.vm-upcall test={} events={}",
                testName, pinningStream.vmUpcallEvents());
        }
        // DEBUG, not INFO: nearly every run has some, from class loading on first use.
        if (pinningStream.singleRoundSites() > 0) {
            log.debug("runner.pinning.single-round test={} sites={}",
                testName, pinningStream.singleRoundSites());
        }
    }

    /**
     * Completes the benchmark and {@return the regression {@code failOnBenchmarkRegression}
     * found, or {@code null}}
     *
     * <p>A regression is a verdict, not a cleanup failure: {@link #execute} throws it only on the
     * success path, after the gate, so a body failure or a {@code failOn} finding still outranks
     * it. Any other failure to complete is logged and does not fail the run.
     */
    private static @Nullable BenchmarkRegressionException completeBenchmark(BenchmarkRecorder benchmarkRecorder) {
        try {
            benchmarkRecorder.complete();
        } catch (BenchmarkRegressionException e) {
            return e;
        } catch (Exception e) {
            log.warn("Benchmark completion failed: {}", e.toString(), e);
        }
        return null;
    }

    /**
     * Tells every round-scoped detector that a round begins, before its workers exist.
     *
     * <p>Round-epoch happens-before: the previous round's workers all finished before
     * {@code latch.await} returned, and the runner thread's submissions start the next round, so
     * rounds are totally ordered through the runner thread. Flushing telemetry first attributes
     * agent-captured accesses still in the ring to the round that produced them (a no-op without
     * the agent); the context's round start then lets the record-based detectors refuse to pair
     * accesses from different rounds, which cannot race. The phase-1 detectors are the context's
     * own registry instances, so that one call reaches them too.
     */
    private static void markRoundStart(AsyncTestContext phase2Context, @Nullable JfrPinningStream pinningStream) {
        TelemetryRegistry.flush();
        phase2Context.markInvocationStart();
        // Before this round's workers start: the stream reports only a site that pinned
        // in two rounds, and the workers already started are the earlier rounds'.
        if (pinningStream != null) {
            pinningStream.markRound();
        }
    }

    /**
     * Closes a round's controlled schedule, releasing any worker still waiting for a turn, and
     * {@return its summary, which the failure report reads to say whether the seed replays}
     */
    private static ControlledSchedule.Summary closeSchedule(ControlledSchedule schedule, String testName,
                                                            int round, long seed) {
        schedule.close();
        ControlledSchedule.Summary summary = schedule.summary();
        log.debug("runner.schedule.round test={} round={} seed={} steps={} switches={} "
                + "escapes={} fallbacks={} outside={}", testName, round, seed,
            summary.steps(), summary.switches(), summary.escapes(),
            summary.fallbacks(), summary.outside());
        return summary;
    }

    /** Says once per run, at INFO, that a controlled schedule had no point to interleave at. */
    private static void announceUnpointedSchedule(String testName) {
        log.info("runner.schedule.unpointed test={} reason=\"no worker reached a "
                + "scheduling point, so the controlled schedule ran each body whole "
                + "and interleaved nothing\" hint=\"run with the agent's fields=true or "
                + "collections=true, or call AsyncTestContext.schedulePoint() "
                + "where a worker may be interrupted\"", testName);
    }

    /**
     * Runs the round's {@code @BeforeEachInvocation} hooks and {@return the first hook failure, or
     * {@code null}} The hooks after a failing one do not run, as with JUnit's {@code @BeforeEach}.
     */
    private static @Nullable Throwable runBeforeHooks(@Nullable Object testInstance, List<Method> hooks) {
        try {
            invokeLifecycleMethods(testInstance, hooks);
            return null;
        } catch (Throwable hookFailure) { // NOPMD - broad: any hook failure ends the round, as before
            return hookFailure;
        }
    }

    /**
     * Runs the round's {@code @AfterEachInvocation} hooks and {@return the failure the round
     * ends with: {@code roundFailure} with a hook failure attached as suppressed, the hook
     * failure when the round itself passed, or {@code null}}
     *
     * <p>The after-hooks deliberately do not run in a bare {@code finally}. Java only
     * auto-suppresses in try-with-resources: when a {@code finally} block throws, the in-flight
     * exception is discarded outright. So a teardown hook that failed used to replace the round's
     * {@code RoundTimeoutError}, taking its thread dump and its suppressed per-worker causes with
     * it and leaving the user a message about a teardown method instead. That fired precisely when
     * the diagnosis mattered most, because after-hooks typically reset the state a timed-out round
     * corrupted, so a corrupt round and a throwing hook are correlated, not independent. Every
     * hook runs, whatever an earlier one threw: the first failure is the one returned when the
     * round passed, and the rest are attached to it as suppressed (#1504).
     */
    private static @Nullable Throwable runAfterHooks(@Nullable Object testInstance, List<Method> hooks,
                                                     @Nullable Throwable roundFailure) {
        Throwable failure = roundFailure;
        // One at a time, as JUnit runs @AfterEach: a hook that throws must not skip the ones after
        // it, which are the superclass teardowns that close what the subclass hooks assumed (#1504).
        for (Method hook : hooks) {
            try {
                invokeLifecycleMethods(testInstance, List.of(hook));
            } catch (Throwable hookFailure) { // NOPMD - broad: any hook failure, same policy
                if (failure == null) {
                    failure = hookFailure;
                } else {
                    failure.addSuppressed(hookFailure);
                }
            }
        }
        return failure;
    }

    /**
     * Discovers the {@code @BeforeEachInvocation} / {@code @AfterEachInvocation} hooks of
     * {@code target}, with the inheritance rules of {@code @BeforeEach} / {@code @AfterEach}.
     *
     * <p>A hook is inherited from a superclass unless a subclass declares a method of the same
     * signature, annotated or not; the subclass method then supersedes it, and is itself a hook
     * only if it carries the annotation. Superseding is decided on the signature alone, as JUnit
     * does, so a private superclass hook is replaced too. Without this rule an overridden hook was
     * collected at both levels, and since {@code Method.invoke} on the superclass method dispatches
     * virtually to the override, the override ran twice per round; an un-annotated override was
     * invoked through its annotated parent although it is not a hook at all.
     *
     * <p>Before-hooks run superclass first and after-hooks subclass first, again as JUnit orders
     * them, so a subclass can rely on its parent's state being set up before its own hook runs and
     * torn down after.
     *
     * @param superclassFirst {@code true} for before-hooks, {@code false} for after-hooks
     */
    private static <A extends java.lang.annotation.Annotation> List<Method> findLifecycleMethods(
            @Nullable Object target, Class<A> annotationType, boolean superclassFirst) {
        if (target == null) return List.of();
        List<List<Method>> levels = new ArrayList<>();
        Set<String> superseded = new java.util.HashSet<>();
        Class<?> klass = target.getClass();
        while (klass != null && klass != Object.class) {
            List<Method> level = new ArrayList<>();
            for (Method m : klass.getDeclaredMethods()) {
                if (m.getParameterCount() != 0 || m.getReturnType() != void.class) {
                    continue;
                }
                // Zero parameters, so the name is the whole signature.
                if (!superseded.add(m.getName())) {
                    continue;
                }
                if (m.isAnnotationPresent(annotationType)) {
                    m.setAccessible(true);
                    level.add(m);
                }
            }
            levels.add(level);
            klass = klass.getSuperclass();
        }
        if (superclassFirst) {
            java.util.Collections.reverse(levels);
        }
        List<Method> found = new ArrayList<>();
        for (List<Method> level : levels) {
            found.addAll(level);
        }
        return found;
    }

    private static void invokeLifecycleMethods(@Nullable Object target, List<Method> methods) {
        if (target == null || methods.isEmpty()) return;
        for (Method m : methods) {
            try {
                m.invoke(target);   // made accessible once, by findLifecycleMethods
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                if (cause instanceof TestAbortedException aborted) {
                    // An assumption in a per-invocation hook aborts, as one in @BeforeEach does (#1578).
                    throw aborted; // NOPMD - PreserveStackTrace: the hook's own abort, with its own stack; only the reflection wrapper is dropped

                }
                throw new RuntimeException("@" + (m.isAnnotationPresent(BeforeEachInvocation.class)
                    ? "BeforeEachInvocation" : "AfterEachInvocation")
                    + " method '" + m.getName() + "' threw: " + cause.getMessage(), cause);
            } catch (IllegalAccessException e) {
                throw new RuntimeException("Cannot invoke lifecycle method: " + m.getName(), e);
            }
        }
    }
}
