package se.deversity.asynctest;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;

import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;
import se.deversity.asynctest.diagnostics.TrustTier;
import se.deversity.vibetags.annotations.AIContract;
import se.deversity.vibetags.annotations.AIPublicAPI;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method as an asynchronous stress test.
 * The test will be executed concurrently across multiple threads
 * using a CyclicBarrier to maximize the chance of race conditions.
 * 
 * Supports detection of:
 * - Deadlocks (with thread dump analysis)
 * - Visibility issues (missing volatile keywords)
 * - Livelocks and thread starvation
 * - Virtual thread pinning issues (Java 21+)
 *
 * <h2>Placement</h2>
 * <ul>
 *   <li><b>Method</b> — the standard usage; the method becomes an async stress test.</li>
 *   <li><b>Class</b> — provides shared configuration for every method in the class
 *       annotated with {@link org.junit.jupiter.api.TestTemplate}. A method-level
 *       {@code @AsyncTest} always takes precedence over the class-level one.</li>
 *   <li><b>Annotation</b> — compose your own reusable annotation, e.g.
 *       <pre>{@code
 *       @Retention(RetentionPolicy.RUNTIME)
 *       @Target(ElementType.METHOD)
 *       @AsyncTest(preset = Preset.ESSENTIALS, threads = 8)
 *       public @interface EssentialsAsyncTest {}
 *       }</pre>
 *       Composed annotations carry a fixed configuration; their attributes cannot be
 *       overridden at the use site.</li>
 * </ul>
 *
 * <h2>Selecting detectors</h2>
 * Detectors are named by {@link DetectorType}: {@link #includes()} selects exactly the listed ones,
 * {@link #preset()} a curated bundle, {@link #detectAll()} every one, and {@link #excludes()}
 * removes from any of these. A bare {@code @AsyncTest} runs {@link Preset#ESSENTIALS}; every
 * detector is the explicit {@code detectAll = true} (#923). The 146 per-detector boolean
 * attributes of 1.12 ({@code detectRaceConditions = true} and the rest) were removed in 1.13.0 (#920).
 */
@AIContract(reason = "Public annotation API used directly in user test methods. Attribute names, types, and defaults are part of the stable public API — any change is a breaking change for all consumers. Detector selection is by DetectorType through includes/excludes/preset/detectAll; never reintroduce a per-detector boolean attribute (removed in 1.13.0, #920). The bare-annotation selection is Preset.ESSENTIALS with detectAll = false (1.13.0, #923): a different default changes what every unchanged test in every consumer detects.")
@AIPublicAPI
@Target({ElementType.METHOD, ElementType.TYPE, ElementType.ANNOTATION_TYPE})
@Retention(RetentionPolicy.RUNTIME)
@TestTemplate
@ExtendWith(se.deversity.asynctest.extension.AsyncTestExtension.class)
@API(status = Status.STABLE)
public @interface AsyncTest {

    /**
     * Number of threads to run concurrently per invocation.
     * Each thread will execute the test method once per invocation round.
     *
     * @return the number of threads that run the test body concurrently in each invocation round
     */
    int threads() default 10;

    /**
     * Optional schedule matrix: when non-empty, the test runs once per entry,
     * each run using that entry as the thread count. The {@link #threads()}
     * value is ignored for runs that use this matrix.
     *
     * <p>Bug-finding sensitivity is often thread-count-dependent — a race that
     * misses at 4 threads can surface reliably at 32, and vice versa. Use this
     * to sweep a range cheaply.
     *
     * <p>Example:
     * <pre>{@code
     * @AsyncTest(threadCounts = {1, 2, 4, 8, 16, 32, 64})
     * void racy_under_contention() { ... }
     * }</pre>
     *
     * <p>Default empty array means "use {@link #threads()}" (legacy behavior).
     *
     * @since 1.6.0
     *
     * @return the thread counts to run the test at, one matrix entry each; empty to use {@link #threads()}
     */
    int[] threadCounts() default {};

    /**
     * Number of times the entire concurrent execution is repeated.
     *
     * @return the number of invocation rounds, each releasing every thread from the barrier at once
     */
    int invocations() default 100;

    /**
     * Whether to use Virtual Threads (Project Loom) instead of standard platform threads.
     * Requires Java 21+.
     *
     * <p>Set this to {@code false} for a body that spins ({@code Thread.onSpinWait()}) until another
     * thread acts. A spinning virtual thread never gives its carrier thread back, so when as many
     * spin as there are carriers, the thread they wait for cannot run and the round times out.
     *
     * @return {@code true} to run the test body on virtual threads instead of a fixed platform-thread pool
     */
    boolean useVirtualThreads() default true;

    /**
     * Maximum time to wait for the entire test (all threads and invocations) to complete.
     * If exceeded, a deadlock is assumed and a JVM Thread dump will be triggered.
     * Default is 5000ms.
     *
     * @return the per-test budget in milliseconds, before {@code async-test.timeout.multiplier} scaling
     */
    long timeoutMs() default 5000;

    /**
     * Virtual thread stress test mode. When enabled, uses aggressive thread counts
     * to detect thread-pinning issues (e.g., synchronized blocks pinning virtual threads).
     * Only applicable when useVirtualThreads=true.
     * 
     * Values:
     * - "OFF" (default): normal testing
     * - "LOW": 100 threads
     * - "MEDIUM": 1,000 threads
     * - "HIGH": 10,000 threads
     * - "EXTREME": 100,000+ threads (may require heap size adjustment)
     *
     * @return the stress level name, or {@code "OFF"} to leave the configured thread count alone
     */
    String virtualThreadStressMode() default "OFF";

    /**
     * Enable every detector, whatever {@link #preset()} says. {@link #includes()} takes precedence
     * over it, and {@link #excludes()} removes detectors from the selection.
     * <p><strong>Default is {@code false}</strong> since 1.13.0 (#923): {@code @AsyncTest} alone runs
     * {@link Preset#ESSENTIALS}, and {@code detectAll = true} is the explicit opt-in to every
     * detector. {@code false} leaves {@link #preset()} in charge.
     * <p>Example: {@code @AsyncTest(detectAll = true)} — every detector.
     * <p>Example: {@code @AsyncTest(includes = DetectorType.DEADLOCKS)} — only deadlock detection.
     *
     * @return {@code true} to enable every detector, subject to {@link #includes()} and {@link #excludes()}
     */
    boolean detectAll() default false;

    /**
     * Curated detector bundle, used when neither {@link #includes()} nor {@code detectAll = true}
     * is set.
     *
     * <ul>
     *   <li>{@link Preset#ESSENTIALS} — 12 high-signal detectors for everyday CI (default since 1.13.0, #923).</li>
     *   <li>{@link Preset#ALL} — every detector, the same selection as {@code detectAll = true}.</li>
     *   <li>{@link Preset#STRICT} — same as ALL, named explicitly.</li>
     *   <li>{@link Preset#CI_FAST} — minimal set for pull-request gates.</li>
     *   <li>{@link Preset#CI_GATE} — the detectors a build can fail on, together with {@link #failOn()} (1.17.0+).</li>
     *   <li>{@link Preset#VIRTUAL_THREADS}, {@link Preset#IO_AND_RESOURCES}, {@link Preset#CRYPTO_AND_SECURITY} and
     *       {@link Preset#KOTLIN} — one domain each, meant to be combined through {@link #presets()} (1.17.0+).</li>
     *   <li>{@link Preset#NONE} — disable all detectors; concurrent execution only.</li>
     * </ul>
     *
     * <p>{@link #excludes()} still applies on top of the preset, letting you trim
     * one or two detectors from a curated bundle.
     *
     * @since 1.6.0
     *
     * @return the curated detector bundle to enable
     */
    Preset preset() default Preset.ESSENTIALS;

    /**
     * Several bundles at once: the run enables the detectors of all of them (#2335).
     *
     * <p>When it is not empty it takes the place of {@link #preset()}, the default {@link Preset#ESSENTIALS} included, so
     * name that one too to keep it: {@code presets = {Preset.ESSENTIALS, Preset.VIRTUAL_THREADS}}. {@link #includes()}
     * and {@link #detectAll()} win over it, and {@link #excludes()} applies on top, as they do for a single bundle.
     *
     * @since 1.17.0
     *
     * @return the bundles to add up, or none to leave {@link #preset()} in charge
     */
    Preset[] presets() default {};

    /**
     * Replay seed for deterministic re-runs.
     *
     * <p>The runner exposes a {@code long} seed per invocation via
     * {@link AsyncTestContext#replaySeed()}. When {@link #replaySeed()} is
     * {@code 0} (default), each invocation gets a fresh random seed and the
     * value is logged on test failure so you can plug it back in. When set
     * explicitly, every invocation uses that exact seed.
     *
     * <p>On its own this does <em>not</em> make thread scheduling deterministic: it
     * gives any RNG-driven input in your test body (sleep jitter, randomised payloads,
     * choice of worker behaviour) a stable starting point. With
     * {@link #controlledSchedule()} the seed also decides the order the workers run
     * in, so a seed that produced an interleaving replays it.
     *
     * <p>Usage pattern:
     * <pre>{@code
     * @AsyncTest
     * void flaky_race() {
     *     long seed = AsyncTestContext.replaySeed();
     *     var rng = new Random(seed);
     *     // ... use rng for any randomised choices in the body
     * }
     * }</pre>
     *
     * @since 1.6.0
     *
     * @return the fixed seed to reproduce a previous run, or {@code 0} to draw a fresh seed per round
     */
    long replaySeed() default 0L;

    /**
     * The seed every round's {@link #replaySeed() replay seed} is drawn from, so a whole run can be
     * repeated and not only one of its rounds.
     *
     * <p>{@link #replaySeed()} puts every round on one seed. That cannot bring back a failure that
     * needs what earlier rounds left behind, because those rounds ran on other seeds (#2108), and a
     * check the test makes after the run has no failing round to name (#2106). With the default,
     * {@code 0}, the runner draws a fresh run seed and prints it, beside the round's own seed, when a
     * round after the first fails, and once the rounds have all completed under
     * {@link #controlledSchedule()}. Set here, it draws the same round seeds in the same order: the
     * body's random choices and, under a controlled schedule no worker escaped, the interleaving of
     * every round. Keep {@code threads}, {@code invocations} and {@link #scheduleDepth()} as they were. {@code runner.config}
     * logs it at DEBUG for every run. Cannot be combined with {@link #replaySeed()}.
     *
     * @since 1.17.0
     *
     * @return the run seed to repeat a previous run, or {@code 0} to draw a fresh one
     */
    long runSeed() default 0L;

    /**
     * Runs each round's workers one at a time, switching between them only at scheduling points,
     * in an order the round's {@link #replaySeed() replay seed} decides.
     *
     * <p>The OS scheduler decides which interleaving a normal round sees, so a failure caught once
     * may not come back. Under a controlled schedule the seed decides it: the seed the runner prints
     * for a failing round, pasted into {@link #replaySeed()}, replays the same interleaving. The order
     * is drawn the way PCT draws it (Burckhardt et al., ASPLOS 2010): every worker gets a random
     * priority, the highest-priority worker that is ready runs, and at a few random points the one
     * running drops to the lowest priority, so each round tries a different interleaving.
     *
     * <p>Scheduling points are every field access the agent weaves ({@code fields=true}), every
     * collection, concurrency-utility, shared-instance and atomic call it substitutes (with
     * {@code collections=true} or {@code fields=true}), and every call to
     * {@link AsyncTestContext#schedulePoint()}. Without any of them, workers never change hands
     * mid-body, so the round interleaves nothing; the run says so once at INFO
     * ({@code runner.schedule.unpointed}).
     *
     * <p>Limits, all by design. Workers run one at a time, so the round explores interleavings under
     * sequential consistency and cannot show a stale read the memory model allows. A woven monitor
     * or {@code ReentrantLock} a paused worker holds is no longer one of them: the schedule knows the
     * holder and runs someone else (#1022). The JVM enters a {@code synchronized} method before any woven
     * call, so with more than two workers it can choose who goes first; the agent option
     * {@code synchronizedMethods=true} leaves that to the seed too (#2113). A worker that blocks outside a point (on a lock the
     * schedule does not track, a sleep, a {@code get}) leaves the
     * schedule until its next point, and runs alongside the next worker until then; each such
     * escape is counted ({@code runner.schedule.round escapes=N}), and only a round with none is
     * guaranteed to replay exactly. A thread the body starts with a woven {@code Thread.start}
     * joins the round at its first point and is interleaved like a worker, and an untimed
     * {@code join} on it waits inside the schedule (#1024). So does a task the body hands to one of
     * the JDK's executors through a woven {@code submit}, {@code execute}, {@code supplyAsync} or
     * {@code runAsync}: it joins the round when it starts on the pool thread and leaves when it
     * ends, and a woven {@code get} or {@code join} on its future waits inside the schedule
     * (#1049). A task given to another executor, a scheduler, a batch, a completion service or a
     * fork/join pool runs outside it, as does a stage of a future on a pool thread. A round in which
     * such work started need not replay either, and the failure line says so ({@code outside=N},
     * #2297).
     *
     * @since 1.13.2
     *
     * @return {@code true} to let the replay seed decide the interleaving
     */
    boolean controlledSchedule() default false;

    /**
     * How many switches of its own a {@link #controlledSchedule() controlled schedule} can make per
     * round: PCT's bug depth, with {@code scheduleDepth - 1} random points at which the running worker
     * drops below the others (#2111).
     *
     * <p>The default of 3 makes two drops. They never switch one worker out twice while its peer still
     * has work left, so a window that needs that, in code with no lock the schedule tracks, no started
     * thread and no rendezvous, is out of its reach; 4 reaches it. A higher depth is not better in
     * general: the more points a round draws, the less likely all of them fall where a given bug needs
     * them, so raise it for a defect free-running threads find and the schedule does not.
     *
     * <p>A {@link #replaySeed() seed} replays an interleaving only at the depth it was drawn at; the
     * line a failing run prints names the depth when it is not 3.
     *
     * @since 1.17.0
     *
     * @return the depth, 1 to 32; anything but 3 needs {@code controlledSchedule = true}
     */
    int scheduleDepth() default 3;

    /**
     * Pauses a worker inside a race window while the others run on, so a check and its act a few
     * instructions apart, too close for the OS scheduler to split, are split in most rounds (#2042).
     *
     * <p>A window is a woven write to a field of an object whose same field the worker read earlier
     * in its body (the read-modify-write of {@code count = count + 1}, with the agent's
     * {@code fields=true}), a woven {@code put}, {@code putIfAbsent}, {@code remove},
     * {@code compute} or {@code merge} of a map key the worker read with {@code get},
     * {@code getOrDefault} or {@code containsKey} (the check-then-act on a key, with
     * {@code collections=true}; not a {@code computeIfAbsent} or {@code remove(key, value)} on a
     * {@code ConcurrentMap}, which check and act in one step), or an
     * {@link AsyncTestContext#schedulePoint()} the test places itself. A map key is matched by
     * equality when it is a {@code String}, a boxed primitive or a {@code UUID}, and by identity
     * otherwise.
     * Each body execution pauses in up to 3 windows, for 20 µs to 1 ms each, drawn over the number
     * of windows a worker met in the previous round; one worker pauses at a time, and a pause ends
     * once the other workers have left their bodies. So it costs at most 3 ms per body execution,
     * and the more windows a body has, the less likely any one of them pauses, except those two
     * workers have both reached, or a {@code schedulePoint()}: one of the 3 pauses is drawn over
     * these alone, so a shared update behind many private ones is still paused in (#2074, #2224). With
     * {@code collections=true}, a thread a worker starts and a task it hands to an executor pause
     * too, sharing a budget of 3 pauses per worker per round, so their pauses add at most 3 ms per
     * worker. Measured on Windows
     * with 2 workers and 100 rounds (2026-12-09): a one-window check-then-act marked with
     * {@code schedulePoint()} was split in 2 rounds plain and 99 perturbed ({@code PerturbationTest}),
     * and a woven {@code count = count + 1} that one worker reaches 5 to 100 µs after the other lost
     * an update in 3 to 11 rounds plain and 99 to 100 perturbed ({@code PerturbationWeavingTest}).
     * Handed to a started thread or a pool task, it lost one in 2 to 23 rounds plain and 99 to 100
     * perturbed on Windows, 39 once on Linux ({@code PerturbationAdoptionTest}), and a {@code get}-then-{@code put} of one key
     * built two values in 1 to 7 rounds plain and 95 to 99 perturbed ({@code PerturbationMapKeyTest}).
     *
     * <p>The round's {@link #replaySeed()} decides where each worker pauses and for how long, but
     * not what the other workers do meanwhile, so a seed does not replay an interleaving: use
     * {@link #controlledSchedule()} for that. The two cannot be combined.
     *
     * @since 1.15.2
     *
     * @return {@code true} to pause workers in race windows
     */
    boolean perturb() default false;

    /**
     * Interrupts one worker per round while it waits inside its body, and fails the round when the
     * body then returns normally with the interrupt flag cleared: the interrupt was lost (#2041).
     *
     * <p>The round's {@link #replaySeed()} picks the worker and a delay within the time its body
     * took the round before; the worker is interrupted the first time it is then found waiting
     * (a sleep, {@code wait}, park, blocking queue, lock or {@code Future.get}) in the body's own
     * code, never in a {@link AsyncTestContext#rendezvous()}. The body passes the interrupt on by
     * throwing any exception (a library may wrap it in its own), or an error that carries an
     * {@code InterruptedException}, or by returning with the flag still set; the runner clears the
     * flag before the next round. A body that throws after the interrupt ends before any later
     * rendezvous, which then breaks for its peers. A run in which no worker was interrupted fails,
     * because it checked nothing. What the runner cannot judge, a partial result returned with the flag
     * kept or an exception that does not mention the interrupt, the body can: it asks
     * {@link AsyncTestContext#interruptInjected()} (#2078).
     *
     * <p>With the agent attached, a value-returning task (a {@code Callable} or {@code Supplier}) the
     * drawn worker hands to a JDK executor through a woven {@code submit} or {@code supplyAsync} is
     * reached too (#2077): odd rounds look for the waiting worker first, even rounds for such a task,
     * and only for one once the run has handed any over. A task that returns its value normally with
     * the flag cleared lost the interrupt, since its reader takes a value computed through an
     * interrupted wait, and fails the round it ends in; one that throws or keeps the flag passes, and
     * so does a body that lets the future's failure out. A {@code Runnable}, which stops by returning,
     * and a thread the body starts are not interrupted. At DEBUG, {@code runner.config} says {@code interrupts=injected}
     * and each round logs {@code runner.interrupt} with the worker drawn, whether the interrupt was
     * sent and the wait it reached (#2079).
     *
     * <p>On the async-findings probes, with no hand-built interrupter: Solr's commit lost the
     * interrupt in {@code FutureTask.get} from {@code DirectUpdateHandler2.commit} (#1996), and
     * Dubbo 3.3's {@code ActiveLimitFilter} in {@code Object.wait} (#2012), each in round 0; the
     * patched {@code ActiveLimitFilter} passed 10 rounds. Cannot be combined with
     * {@link #controlledSchedule()} or {@link #perturb()}, which park workers themselves.
     *
     * @since 1.15.2
     *
     * @return {@code true} to interrupt a waiting worker each round and check the body passes it on
     */
    boolean injectInterrupts() default false;

    /**
     * Adds this many rounds after the {@link #invocations()} ones, with the agent's code taken out of the classes
     * for as long as they last (#2334).
     *
     * <p>Woven code is slower, and with {@code fields=true} that alone can keep a race from happening: the test's own
     * assertion that fails in every other round without the agent then passes, and nothing says so. Set this on a test
     * whose body or after-hooks check a result. The detectors see the other rounds, and here the body's checks run
     * against the code at its own speed.
     *
     * <p>These rounds:
     * <ul>
     *   <li>run after the others passed, {@link #failOn()} included, with a {@link #timeoutMs()} of their own;
     *   <li>get no verdict from a detector, since the detectors miss the locks and hand-offs the agent shows them;
     *   <li>are left to the operating system's scheduler, also with {@link #controlledSchedule()}, and inject no
     *       interrupts;
     *   <li>run while no other {@code @AsyncTest} does, because the classes belong to the whole JVM. A run in another
     *       thread waits for them, and they wait up to {@code timeoutMs} for the runs in progress. When those do not
     *       end, they are left out with a {@code runner.uninstrumented.skipped} warning.
     * </ul>
     *
     * <p>Without the agent they are ordinary extra rounds, so a body runs equally often either way.
     * {@code -Dasync-test.uninstrumentedRounds=N} sets it for every {@code @AsyncTest} that does not.
     *
     * @since 1.17.0
     *
     * @return how many rounds to add, 0 for none
     */
    int uninstrumentedRounds() default 0;

    /**
     * Specific detectors to exclude from whatever {@link #includes()}, {@link #preset()} or
     * {@link #detectAll()} selected. Use {@link DetectorType} to specify which detectors to skip.
     * <p>Example: {@code @AsyncTest(detectAll = true, excludes = {DetectorType.BUSY_WAITING})}
     *
     * @return the detectors to switch off, which win over every other selection
     */
    DetectorType[] excludes() default {};

    /**
     * Detectors to switch off by id: a third-party detector's own
     * {@link se.deversity.asynctest.spi.Detector#id() id}, or a built-in's
     * {@link DetectorType} name, which then excludes that type as {@link #excludes()} would.
     *
     * <p>Example: {@code @AsyncTest(excludeIds = {"com.acme.pool-misuse"})}
     *
     * @since 1.13.0
     *
     * @return the detector ids to switch off; an id no detector declares is ignored
     */
    String[] excludeIds() default {};

    /**
     * Enable exactly the listed detectors and nothing else.
     *
     * <p>When non-empty, this attribute takes precedence over {@link #preset()} and
     * {@link #detectAll()}: only the listed {@link DetectorType}s are active.
     * {@link #excludes()} still applies on top and wins on conflict.
     *
     * <p>Example: {@code @AsyncTest(includes = {DetectorType.DEADLOCKS, DetectorType.RACE_CONDITIONS})}
     * — only deadlock and race-condition detection.
     *
     * <p>Default empty array means "no opinion" — {@link #preset()} /
     * {@link #detectAll()} semantics apply unchanged.
     *
     * @since 1.7.0
     *
     * @return the only detectors to enable; a non-empty value overrides {@link #preset()} and {@link #detectAll()}
     */
    DetectorType[] includes() default {};

    /**
     * Severity threshold at or above which detector findings fail this test.
     *
     * <p>After the N×M run completes, every enabled detector is analyzed.
     * Findings at or above this threshold throw an {@link AssertionError};
     * findings below it are printed and fired to registered
     * {@link AsyncTestListener}s but do not fail the test.
     *
     * <p>The default {@link FailOn#NONE} preserves the legacy report-only
     * behavior. Set {@code failOn = FailOn.HIGH} in CI to gate merges on
     * serious findings while still surfacing lower-severity ones.
     *
     * <p>Known findings can be suppressed via a baseline file:
     * {@code -Dasync-test.baseline=<path>} to apply,
     * {@code -Dasync-test.baseline.update=true} to record current findings
     * instead of failing. Each baseline line is
     * {@code com.example.MyTest#myMethod | DetectorName}.
     *
     * @since 1.7.0
     *
     * @return the lowest finding severity that should fail the test
     */
    FailOn failOn() default FailOn.NONE;

    /**
     * Lowest {@link TrustTier} a finding's detector must carry before {@link #failOn()} may act on
     * it.
     *
     * <p>{@code failOn} asks how bad a finding would be if it were real. This asks whether it is
     * real. The two are independent, and a merge gate needs both: of the 142 detectors, three are
     * backed today by a measured case that fires on the bug and stays silent on its correctly
     * synchronized twin, while most of the rest report a pattern they cannot fully model and mean
     * "go and look" rather than "this is broken".
     *
     * <p>The default {@link TrustTier#ADVISORY} is the weakest tier, so it filters nothing and the
     * gate behaves exactly as it did before this attribute existed. Set
     * {@code minTrust = TrustTier.VERDICT} on a merge gate to fail only on findings the library
     * can stand behind without a human reading the report first. Findings below the floor are
     * still printed and still fired to every {@link AsyncTestListener}; they just do not fail the
     * build.
     *
     * <p>Which detector carries which tier, and the evidence behind it, is in
     * {@code DetectorTrust} and {@code docs/analysis/detector-accuracy-eval.md}.
     *
     * @since 1.9.7
     *
     * @return the lowest trust tier whose findings may fail the test
     */
    TrustTier minTrust() default TrustTier.ADVISORY;

    // ============= Phase 2: Advanced Detectors =============

    // ============= Phase 2: Additional Monitors =============

    // ============= Phase 2: Additional Concurrency Detectors =============

    // ============= Phase 2: Advanced Concurrency Utilities =============

    // ============= Phase 4: Infrastructure & Resource Management =============

    // ============= Phase 5: Thread-Safety of Common Types =============

    // ============= Phase 6: Virtual Thread Concurrency (Java 21+) =============

    // ============= Phase 7: High-Level Concurrency Patterns =============

    // ============= Benchmarking =============

    /**
     * Enable benchmarking for this test method.
     * When true, execution times are recorded and compared against baselines.
     *
     * @return {@code true} to record per-invocation timings and compare them against the stored baseline
     */
    boolean enableBenchmarking() default false;

    /**
     * Regression threshold percentage.
     * If execution time increases by more than this percentage compared to baseline,
     * a regression is detected.
     * Default is 20% (0.2 = 20%).
     *
     * @return the fraction by which a run may slow against its baseline before counting as a regression
     */
    double benchmarkRegressionThreshold() default 0.2;

    /**
     * Fail the test on benchmark regression.
     * If true, a regression exceeding the threshold will cause test failure: the run throws a
     * {@code BenchmarkRegressionException} once every round passed and the {@code failOn} gate let it
     * through, so a body failure or a gated finding is still what the test reports. Up to 1.14.0
     * the runner caught the exception and logged it, so the test passed.
     * If false, only a warning is logged.
     *
     * @return {@code true} to fail the test when a benchmark regression exceeds the threshold
     */
    boolean failOnBenchmarkRegression() default false;

    // ============= Phase 8: Lifecycle & Structural Correctness =============

    // Phase 9 (Repository & Environment State) held detectUncommittedChanges until its
    // removal after 1.7.2 — a git-status environment check, not a concurrency property.

    // ============= Phase 10: API Traps & Subtle Concurrency Bugs =============

    // ============= Phase 11: Thread-Safety of Additional Types & Patterns =============

    // ============= Phase 12: Operational & Hygiene Concurrency Issues =============

    // ============= Phase 13: Additional concurrency-bug categories (1.0.0+) =============

    // ============= License Gating (Integration) =============

    /**
     * Keygen Account ID. Defaults to System property 'keygen.account.id' if empty.
     *
     * @return the Keygen account id, or empty to take it from the environment
     */
    String keygenAccountId() default "";

    /**
     * Keygen API Key. Defaults to System property 'keygen.api.key' if empty.
     *
     * @return the Keygen API key, or empty to take it from the environment
     */
    String keygenApiKey() default "";

    /**
     * Keygen Product Id. Defaults to System property 'keygen.product.id' if empty.
     *
     * @return the Keygen product id, or empty to take it from the environment
     */
    String keygenProductId() default "";

    /**
     * LemonSqueezy store subdomain (e.g. 'acme' for acme.lemonsqueezy.com).
     *
     * @return the Lemon Squeezy store id, or empty to take it from the environment
     */
    String lemonSqueezyStore() default "";

    /**
     * License key for Keygen validation. Defaults to System property 'license.key' if empty.
     *
     * @return the license key, or empty to take it from the environment
     */
    String licenseKey() default "";

    /**
     * When true, use mock mode for LicenseGate (no network calls). Defaults to System property 'license.mock.mode' if empty.
     *
     * @return {@code true} to bypass the license check for this test
     */
    boolean licenseMockMode() default false;
}

