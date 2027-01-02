package se.deversity.asynctest.agent;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.dynamic.scaffold.MethodGraph;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.matcher.ElementMatchers;
import net.bytebuddy.utility.AsmClassReader;
import net.bytebuddy.utility.AsmClassWriter;
import net.bytebuddy.utility.JavaModule;
import se.deversity.asynctest.telemetry.ClassInitHooks;
import se.deversity.asynctest.telemetry.TelemetryRegistry;
import se.deversity.asynctest.telemetry.WovenCode;
import se.deversity.vibetags.annotations.AICore;

import java.lang.instrument.Instrumentation;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicIntegerArray;
import org.jspecify.annotations.Nullable;

/**
 * Java instrumentation agent that injects access telemetry into application classes by weaving
 * their JavaBean accessors, so detectors observe reads and writes without manual
 * {@code recordFieldAccess()} callbacks.
 *
 * <p><strong>What it does and does not see.</strong> The unit of observation is an accessor
 * <em>call</em>, not a field access: the weaver matches {@link ElementMatchers#isGetter()} and
 * {@link ElementMatchers#isSetter()}, so a field reached only from inside a method body, such as
 * the {@code count++} in an {@code increment()}, produces no event. Code that goes through getters
 * and setters is covered; code that touches its fields directly is not, and needs the manual
 * recording hooks on {@code AsyncTestContext}.
 *
 * <h2>Motivation</h2>
 * The baseline approach requires test authors to pollute production service code with
 * detector hooks (e.g. {@code recordFieldAccess("count", count)}). This:
 * <ul>
 *   <li>Increases cognitive overhead and is prone to omission</li>
 *   <li>Changes JIT profiling, potentially hiding or creating races</li>
 *   <li>Couples production code to the test framework</li>
 * </ul>
 *
 * <h2>Approach</h2>
 * Using <a href="https://bytebuddy.net">Byte Buddy</a>, this agent intercepts every
 * getter and setter at class-load time and inserts an {@link Advice @Advice} prologue
 * that routes to {@link TelemetryRegistry#recordAccess(long, String, boolean)}. The
 * read/write decision is bound at instrumentation time rather than recomputed on every
 * call: getters (matched by {@link ElementMatchers#isGetter()}) are woven with
 * {@link ReadAccessAdvice} and setters (matched by {@link ElementMatchers#isSetter()})
 * with {@link WriteAccessAdvice}. Each advice supplies a single
 * {@link Advice.Origin @Advice.Origin}-derived identifier — a compile-time constant
 * baked into the woven class's constant pool — and a hardcoded {@code isWrite} flag, so
 * the prologue performs no string concatenation and no allocation per intercepted call.
 * The intercepted classes themselves require no modification.
 *
 * <h2>Attachment</h2>
 * There are two ways to attach the agent:
 * <ul>
 *   <li><b>Launch flag (static attach).</b> Add to the JVM launch command:
 *       <pre>{@code -javaagent:async-test-agent-<version>.jar}</pre>
 *       This routes through {@link #premain(String, Instrumentation)} before
 *       {@code main()} runs, so every subsequently loaded class is woven at load time.</li>
 *   <li><b>Runtime self-attach (dynamic attach).</b> Call
 *       {@link #selfAttach()} / {@link #selfAttach(String)} from test setup (for example
 *       a JUnit {@code @BeforeAll} method). This uses Byte Buddy's
 *       {@code byte-buddy-agent} to attach the very same agent to the running JVM via
 *       {@link #agentmain(String, Instrumentation)} — no launch-flag edit required. See
 *       {@link #selfAttach(String)} for the retransformation semantics that let it also
 *       re-weave already-loaded classes.</li>
 * </ul>
 * The library JAR is agent-capable: its MANIFEST includes {@code Premain-Class},
 * {@code Agent-Class}, and {@code Can-Retransform-Classes: true}.
 *
 * <h2>Scope</h2>
 * Instrumentation candidates are filtered by the ignore matcher built in
 * {@link #ignoreMatcher()}, which excludes types by name prefix
 * ({@code java.}, {@code jdk.}, {@code sun.}, {@code com.sun.}, {@code net.bytebuddy.}
 * and this library's own {@code se.deversity.asynctest.} package) as well as
 * {@linkplain ElementMatchers#isSynthetic() synthetic} types (e.g. lambda classes).
 * In addition, {@code premain} ignores every type loaded by the
 * {@linkplain ElementMatchers#isBootstrapClassLoader() bootstrap class loader}. This
 * combined matcher restores the exclusions that Byte Buddy applies by default (its own
 * classes, synthetic types, bootstrap-loaded types), which a bare {@code ignore(...)}
 * call would otherwise replace, preventing recursive instrumentation of JDK internals
 * and Byte Buddy itself.
 *
 * <p>The candidate set can be narrowed and widened via {@code agentArgs} (see
 * {@link AgentOptions}): {@code includes=} restricts the positive match to the named
 * package prefixes, while {@code excludes=} appends extra prefixes to the ignore
 * matcher. With no arguments the agent instruments every non-ignored class, exactly as
 * before.
 *
 * @since 1.6.0
 */
@AICore(
    sensitivity = "Critical",
    note = "The INSTALLED gate must stay at-most-once per JVM: every entry point (premain, agentmain, selfAttach) races on one compareAndSet, and a second transformer would double-weave and double-count every access. Nothing may throw out of premain, since an exception there aborts JVM startup: install() catches Throwable and releases the gate. Both modes decorate the class file rather than rebase or redefine it (#1467, #715) and compile only the declared-method graph (#1985), and agentmain keeps RETRANSFORMATION + disableClassFormatChanges(), which is safe only while no weaver adds a member. Every weaver is stack-neutral and branch-free, so frames stay valid and only maxStack grows: COMPUTE_MAXS, never COMPUTE_FRAMES, which would load classes from inside the agent. ComputeWeaver alone adds an exception handler, and writes that handler's frame itself. SynchronizedMethodBlocks is no weaver but a transformer ahead of them: it clears a method's synchronized flag, which the JVM allows only as a class first loads, so it must clear it again on every retransformation of that class and never on one loaded before (#2113). Both modes use InitializationStrategy.NoOp, because Byte Buddy's self-injection made virtual threads pin on the Nexus lock (#984). A class whose loader cannot see the library is left unwoven (#1833), and module openings go only to the module of the library copy a loader resolves and fail silently (#659, #668, #855). The exact sequence each weaver inserts, the mode it runs in, and the module openings are in docs/agent/weaving.md; change that page with the weaver."
)
public final class AsyncTestAgent {

    /**
     * At-most-once install gate, shared by every entry point ({@link #premain},
     * {@link #agentmain}, and {@link #selfAttach}). The first entry point to win the
     * {@code compareAndSet(false, true)} performs the weaving install; all later calls —
     * whether a redundant {@code premain}/{@code agentmain} or a {@code selfAttach} that
     * follows a launch-flag attach — return as no-ops. This makes self-attach idempotent
     * and guarantees a single transformer is installed per JVM, so a class's accessors are
     * never double-woven.
     */
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);

    /**
     * How many already-loaded classes go into one {@code retransformClasses} call.
     *
     * <p>Any bound would do; what matters is that there is one. The JVM's call is all-or-nothing,
     * so an unbounded batch means one unretransformable class costs every other class its
     * weaving. A few hundred keeps the number of JVM round trips small while leaving a failure
     * something the splitting reallocator can isolate in a handful of halvings.
     */
    static final int RETRANSFORM_BATCH_SIZE = 256;

    private AsyncTestAgent() {}

    /**
     * JVM agent entry point invoked before {@code main()}.
     *
     * <p>The {@code agentArgs} string is an optional list of {@code key=value} entries
     * (separated by {@code ,} or {@code ;}) parsed by {@link AgentOptions}:
     * <ul>
     *   <li>{@code includes=<prefix>[;<prefix>...]} — instrument only types whose name
     *       starts with one of the prefixes (narrows the positive match).</li>
     *   <li>{@code excludes=<prefix>[;<prefix>...]} — never instrument types whose name
     *       starts with one of the prefixes (appended to the ignore matcher).</li>
     *   <li>{@code debug=true} — enable verbose diagnostics: log every instrumented type
     *       and emit full stack traces for instrumentation errors (see
     *       {@link DiagnosticListener}).</li>
     * </ul>
     * Example:
     * <pre>{@code -javaagent:async-test-agent.jar=includes=com.myapp;excludes=com.myapp.dto}</pre>
     * Whitespace is trimmed, empty entries are skipped, and unknown keys are ignored.
     * A {@code null} or blank argument leaves the default behavior (instrument every
     * non-ignored class) unchanged. Parsing never throws — an exception thrown from
     * {@code premain} would abort JVM startup.
     *
     * @param agentArgs  optional {@code includes}/{@code excludes} configuration, or
     *                   {@code null}
     * @param inst       the instrumentation handle provided by the JVM
     */
    public static void premain(@Nullable String agentArgs, Instrumentation inst) {
        // Static attach: classes are woven as they load, so retransformation of
        // already-loaded classes is unnecessary.
        install(agentArgs, inst, false);
    }

    /**
     * JVM agent entry point invoked when the agent is attached to an <em>already
     * running</em> JVM (dynamic attach) — either through the Attach API or via
     * {@link #selfAttach(String)}.
     *
     * <p>Unlike {@link #premain}, dynamic attach happens after arbitrary application
     * classes have already been loaded. To weave those already-loaded classes this entry
     * point installs with
     * {@link AgentBuilder.RedefinitionStrategy#RETRANSFORMATION} and
     * {@link AgentBuilder.Default#disableClassFormatChanges()}. The injected
     * {@link Advice} only inlines a method-entry prologue — it adds no fields, methods, or
     * interfaces — so the class schema is unchanged and retransformation is safe;
     * accessors of classes loaded <em>before</em> attach are therefore re-woven in place,
     * exactly like classes loaded afterwards. This behaviour is verified by
     * {@code SelfAttachTest}.
     *
     * <p>The {@code agentArgs} string is parsed identically to {@link #premain} (see
     * {@link AgentOptions}). Guarded by the shared at-most-once install gate, so a
     * {@code premain} attach followed by a dynamic attach installs only one transformer.
     *
     * @param agentArgs optional {@code includes}/{@code excludes}/{@code debug}
     *                  configuration, or {@code null}
     * @param inst      the instrumentation handle provided by the attach mechanism; must
     *                  support retransformation
     * @since 1.7.0
     */
    public static void agentmain(@Nullable String agentArgs, Instrumentation inst) {
        // Dynamic attach: re-weave classes that were already loaded before attach.
        install(agentArgs, inst, true);
    }

    /**
     * Attaches the agent to the currently running JVM at runtime, with no
     * {@code agentArgs}, so that <em>every</em> non-ignored class is instrumented.
     * Equivalent to {@code selfAttach(null)}.
     *
     * @throws IllegalStateException if the JVM forbids self-attachment; see
     *                               {@link #selfAttach(String)}
     * @since 1.7.0
     */
    public static void selfAttach() {
        selfAttach(null);
    }

    /**
     * Attaches the agent to the currently running JVM at runtime — no
     * {@code -javaagent:} launch flag required.
     *
     * <p>Obtains an {@link Instrumentation} handle via Byte Buddy's
     * {@link ByteBuddyAgent#install()} and routes it through the same install path as
     * {@link #agentmain}. Because dynamic attach runs after classes have loaded, the
     * install uses retransformation: accessors of classes loaded <em>before</em> the call
     * are re-woven in place, in addition to classes loaded afterwards (verified by
     * {@code SelfAttachTest}).
     *
     * <h4>When to call</h4>
     * Call once from test setup — for example a JUnit {@code @BeforeAll} method — before
     * the code under test exercises the accessors you want to observe. Then consume the
     * events through {@link TelemetryRegistry} (or a higher-level bridge).
     *
     * <h4>Idempotency and interaction with {@code -javaagent}</h4>
     * This method is idempotent and at-most-once per JVM: it shares the
     * {@link #INSTALLED} gate with {@link #premain} and {@link #agentmain}. If the agent
     * was already attached (via the launch flag or a prior {@code selfAttach}), the call
     * returns immediately without attaching again or double-weaving. It is therefore safe
     * to call unconditionally even when a {@code -javaagent:} flag may already be present,
     * and safe to call concurrently from multiple threads.
     *
     * <h4>Failure, and why this is not the recommended route</h4>
     * Loading an agent into a running JVM prints a warning on JDK&nbsp;21 and later, and JEP 451
     * says a future JDK will refuse it by default; a JVM started with
     * {@code -XX:-EnableDynamicAgentLoading} refuses it today. {@code allowAttachSelf} is not the
     * switch that matters: when self-attach is off, Byte Buddy attaches from a helper process. When
     * the load is refused (or otherwise fails) this method throws an {@link IllegalStateException}
     * rather than swallowing the error, and the message names the startup route, the
     * {@code -javaagent:} launch flag, which keeps working ({@code SelfAttachRefusedTest}).
     *
     * @param agentArgs optional {@code includes}/{@code excludes}/{@code debug}
     *                  configuration (see {@link AgentOptions}), or {@code null} to
     *                  instrument every non-ignored class
     * @throws IllegalStateException if the JVM refuses to load an agent at runtime (for
     *                               example {@code -XX:-EnableDynamicAgentLoading}) or the
     *                               attach otherwise fails
     * @since 1.7.0
     */
    public static void selfAttach(@Nullable String agentArgs) {
        // Fast path: if a launch-flag premain (or a prior selfAttach) already installed the
        // transformer, skip the attach entirely. The authoritative at-most-once guarantee
        // is still the INSTALLED CAS inside install(), which also makes concurrent
        // selfAttach() calls safe: at most one wins and installs.
        if (INSTALLED.get()) {
            return;
        }
        Instrumentation inst;
        try {
            inst = ByteBuddyAgent.install();
        } catch (RuntimeException | Error ex) {
            throw new IllegalStateException(
                    "AsyncTestAgent.selfAttach() could not load the agent into the running JVM. "
                    + "This JVM refuses agents loaded at runtime (-XX:-EnableDynamicAgentLoading, "
                    + "which JEP 451 makes the default in a future JDK), or attaching failed for "
                    + "another reason given below. Attach at startup instead: "
                    + "-javaagent:async-test-agent-<version>.jar (docs/agent/attaching.md).", ex);
        }
        install(agentArgs, inst, true);
    }

    /**
     * Shared installation path used by {@link #premain} (static attach) and
     * {@link #agentmain} / {@link #selfAttach} (dynamic attach). Parses {@code agentArgs},
     * builds the ignore/type matchers from the resulting {@link AgentOptions}, and
     * installs the weaving agent on {@code inst}.
     *
     * <p>Guarded by the {@link #INSTALLED} at-most-once gate: the first caller to win the
     * CAS installs the transformer; every later call returns without installing, so a
     * single transformer is active per JVM and accessors are never double-woven.
     *
     * @param agentArgs   the raw agent argument string, or {@code null}
     * @param inst        the instrumentation handle to install on
     * @param retransform when {@code true}, install with
     *                    {@link AgentBuilder.RedefinitionStrategy#RETRANSFORMATION} and
     *                    {@link AgentBuilder.Default#disableClassFormatChanges()} so
     *                    already-loaded classes are re-woven (dynamic attach); when
     *                    {@code false}, only classes loaded after install are woven
     *                    (static attach)
     */
    private static void install(@Nullable String agentArgs, Instrumentation inst, boolean retransform) {
        if (!INSTALLED.compareAndSet(false, true)) {
            // Another entry point already installed the transformer for this JVM.
            return;
        }
        // Everything below is fallible, and this method runs from premain, where a propagating
        // exception aborts JVM startup before main() — the consumer's whole build dies, with a
        // stack trace pointing at an agent they added for diagnostics. The realistic trigger is
        // NoClassDefFoundError from TelemetryRegistry.start(): TelemetryRegistry lives in
        // async-test-lib, which is deliberately NOT shaded into this jar (relocating it would
        // make the advice feed a different registry than TelemetryBridge drains, silently
        // breaking the pipeline), so attaching to a JVM without the library on the system
        // classloader lands here. Degrading to "agent does nothing" is strictly better than
        // killing the JVM: the runner already logs runner.agent.absent when no events arrive.
        //
        // The gate is released on failure. It is claimed before the fallible work so that
        // concurrent callers cannot both install, but leaving it set after a failed install
        // would wedge the JVM in a state where a transformer was never installed and every
        // later selfAttach() takes the fast path and silently no-ops forever.
        try {
            installUnguarded(agentArgs, inst, retransform);
        } catch (Throwable t) { // NOPMD - broad by design: premain must never propagate
            INSTALLED.set(false);
            System.err.println("[ASYNC-TEST-AGENT] Agent installation failed; continuing without "
                    + "instrumentation. Detectors that rely on woven accesses will report "
                    + "nothing. Cause: " + t);
        }
    }

    /** The classes ConcurrentHashMap resolves only under contention, on a resize or a long bin (#2093). */
    private static final List<String> CHM_LAZY_CLASSES = List.of("java.util.concurrent.ThreadLocalRandom",
            "java.util.concurrent.ConcurrentHashMap$ForwardingNode",
            "java.util.concurrent.ConcurrentHashMap$TreeBin", "java.util.concurrent.ConcurrentHashMap$TreeNode");

    /**
     * Performs the actual install. Separated from {@link #install} so the at-most-once gate and
     * its failure handling stay readable, and so every throwing path has exactly one catch.
     *
     * @param agentArgs   the raw agent argument string, or {@code null}
     * @param inst        the instrumentation handle to install on
     * @param retransform whether to re-weave already-loaded classes
     */
    private static void installUnguarded(@Nullable String agentArgs, Instrumentation inst,
                                         boolean retransform) {
        // Loaded before the transformer exists: the first load of a class runs the transformer on
        // the loading thread, and Byte Buddy keeps its circularity lock in a ConcurrentHashMap whose
        // counter, under contention, resolves ThreadLocalRandom. When the class being loaded was
        // ThreadLocalRandom itself, that resolution failed with ClassCircularityError, the JVM
        // cached the failure in ConcurrentHashMap's constant pool, and every contended map in the
        // JVM threw it from then on (139 of 173 corpus agent pairs on JDK 27, #2093). A resize of that
        // map, with more than 12 threads inside the transformer, needs ForwardingNode the same way,
        // and a plain JVM loads none of these before main.
        for (String lazy : CHM_LAZY_CLASSES) {
            try {
                Class.forName(lazy, true, null); // by name: SpotBugs reads current() as a predictable random draw
            } catch (ClassNotFoundException | LinkageError e) { // NOPMD EmptyCatchBlock - best effort: a JDK that renamed it needs none, and this must not stop the install
                // nothing to load
            }
        }
        TelemetryRegistry.start();
        // The handle the stale-caller re-weave needs, before any class is woven (#715). Only a
        // JVM that can retransform is any use to it, and premain's can: the classes it re-weaves
        // are already defined by the time the trigger fires.
        if (inst.isRetransformClassesSupported()) {
            StaleCallerRetransformer.useInstrumentation(inst);
        }

        AgentOptions options = AgentOptions.parse(agentArgs);

        // Byte Buddy's AgentBuilder.ignore(...) REPLACES the built-in default ignore
        // matcher, so this call must re-establish every exclusion the default provided:
        // name-based prefixes and synthetic types (see ignoreMatcher()) plus every type
        // loaded by the bootstrap class loader. Any user-supplied excludes= prefixes are
        // folded into the same type-level matcher. A RawMatcher lambda composes these
        // with OR semantics (the two-argument ignore(typeMatcher, classLoaderMatcher)
        // overload would AND them, which is not what we want here).
        ElementMatcher<? super TypeDescription> typeIgnore = ignoreMatcher(options.excludes());
        ElementMatcher<? super ClassLoader> bootstrapIgnore = ElementMatchers.isBootstrapClassLoader();

        // Only the dynamic-attach path needs the coverage check: premain weaves at load time,
        // so "loaded but never consulted" is an empty set by construction.
        AttachCoverageReport.Discovery discovery =
                retransform ? new AttachCoverageReport.Discovery() : null;
        AgentBuilder builder = new AgentBuilder.Default(byteBuddy())
                .with(new TransformingThreads())
                // No weaver registers a loaded-type initializer: each is an ASM visitor or inline
                // advice, and the retransformation path below has always run with NoOp through
                // disableClassFormatChanges(). Byte Buddy's default for a class woven as it loads,
                // self-injection, still added a <clinit> to every one that loads
                // net.bytebuddy.dynamic.Nexus through the system class loader, so virtual threads
                // initializing woven classes at once contended on that loader's lock and the JVM
                // reported them pinned, in code that has no initializer at all (#984).
                .with(AgentBuilder.InitializationStrategy.NoOp.INSTANCE)
                .with((AgentBuilder.TransformerDecorator) WovenFromBytes::new)
                // Every weaver is a visitor (the @AICore note lists them) and none intercepts or
                // adds a member, so a class is decorated: its own class file goes through the
                // visitors, and what they leave alone stays as it was. The two other strategies
                // write the class again from Byte Buddy's description of it. Rebasing describes
                // every method generically before a visitor runs, and kotlinc gives a generic value
                // class static -impl methods whose signatures name the class's type variable, which
                // Byte Buddy cannot resolve from a static method: the class failed with "Cannot
                // resolve S" and was left unwoven (kotlinx's SegmentOrClosed, #1467). Redefining, the
                // default of disableClassFormatChanges() below unless this is set before it, described
                // a local class from its bytes as an anonymous one, and a Groovy closure woven by a
                // runtime attach then failed every call it linked with a NullPointerException.
                .with(AgentBuilder.TypeStrategy.Default.DECORATE)
                .with(discovery == null
                        ? new DiagnosticListener(options.debug())
                        : new AgentBuilder.Listener.Compound(
                                new DiagnosticListener(options.debug()), discovery));
        if (retransform) {
            // Dynamic attach: re-weave already-loaded classes. No weaver adds a member (the
            // @AICore note above lists every insertion), so disableClassFormatChanges() keeps
            // retransformation schema-safe.
            //
            // Batching and the reallocator are not tuning. Byte Buddy's default hands every
            // loaded class to Instrumentation.retransformClasses in ONE call, and that call is
            // all-or-nothing: a single type the JVM refuses re-weaves none of the others, and
            // the default RedefinitionStrategy.Listener swallows the failure. Attaching to a
            // suite with a large classpath therefore silently degraded to "weave only what
            // loads from here on", which is the failure the corpus eval hit when four more
            // libraries joined its classpath: instrumented types fell from 1074 to 200 and
            // every subject loaded before the attach went quiet. Fixed batches bound the blast
            // radius, the splitting reallocator halves a failing batch until the offending type
            // is alone, and RetransformDiagnosticListener says which type that was instead of
            // leaving a user to wonder why their detectors went silent.
            builder = builder
                    .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                    .with(AgentBuilder.RedefinitionStrategy.BatchAllocator.ForFixedSize
                            .ofSize(RETRANSFORM_BATCH_SIZE))
                    // Reiterating, not the default SinglePass, and the ordering of these two
                    // calls is the builder's, not a preference: with(BatchAllocator) narrows to
                    // the interface that declares with(DiscoveryStrategy).
                    //
                    // A class that loads on this thread during the pass does so inside the
                    // circularity lock doInstall holds for the whole of it, and
                    // ExecutingTransformer returns NO_TRANSFORMATION for it without calling any
                    // listener. SinglePass took its getAllLoadedClasses() snapshot before it
                    // existed, so retransformation never revisits it either: woven by nothing,
                    // with no error and no log line anywhere. Describing a loaded class used to
                    // load every type its signatures name (#321) and WovenFromBytes stops that,
                    // but a class loader that is asked for bytes, or the JVM's verifier, can
                    // still load one. Reiterating re-queries the loaded set until it stops
                    // growing, which is the pass that picks it up.
                    .with(AgentBuilder.RedefinitionStrategy.DiscoveryStrategy.Reiterating.INSTANCE)
                    .with(new AgentBuilder.RedefinitionStrategy.Listener.Compound(
                            AgentBuilder.RedefinitionStrategy.Listener.BatchReallocator.splitting(),
                            new RetransformDiagnosticListener(options.debug())))
                    .disableClassFormatChanges();
        } else if (inst.isRetransformClassesSupported()) {
            // Registered as one the JVM calls again on a retransformation, or no loaded class can be
            // woven a second time: StaleCallerRetransformer's request then did nothing here, and only a
            // dynamic attach had the fix of #715. redefineOnly() names no class, so the install itself
            // still re-weaves none: what loaded before premain belongs to the JDK or an earlier agent.
            // The JVM calls such a transformer after the others, so JaCoCo's probes are in place by then
            // whichever -javaagent: comes first.
            builder = builder.with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION).redefineOnly();
        }
        WovenCodeSwitch[] codeSwitch = new WovenCodeSwitch[1];
        if (inst.isRetransformClassesSupported()) {
            builder = builder.with((AgentBuilder.TransformerDecorator) weaving -> codeSwitch[0] = new WovenCodeSwitch(weaving, inst));
        }
        boolean weaveFields = options.fields();
        // The library copy the agent's own loader resolves reads a ReentrantLock's owner at analysis
        // in every mode (#855), and with field weaving the JDK's implementation of a pre-attach
        // updater (#659); the transformer below does the same for the copy each woven loader
        // resolves, and opens nothing else (#668).
        UpdaterAccess.openTo(inst, AsyncTestAgent.class.getClassLoader(), null, weaveFields,
                options.collections());
        // Resolved once, here, rather than per transformation: the hook class lives in the library
        // jar, and a classpath that cannot see it must fail while installing the agent, not later
        // from inside somebody's woven test body.
        List<AsmVisitorWrapper> collectionSubstitutions =
                options.collections() ? collectionSubstitutions() : List.of();
        // With field or array weaving the lock calls come along: a field or an element written under a
        // ReentrantLock the agent did not see reads as written with no lock, a false finding on correct
        // code (#1869). So do the waits, for a controlled schedule: it knows the monitors these modes
        // weave, and kept one from the thread that was to notify its waiter (#2218).
        // With collections=true both are in the list above.
        boolean weaveAccesses = weaveFields || options.arrays();
        List<AsmVisitorWrapper> lockSubstitutions = weaveAccesses && !options.collections()
                ? lockAndWaitSubstitutions() : List.of();
        // A lock its owner releases in close(), as Chronicle Map's query context does (#1986). Kept
        // out of the list above because it must be the innermost wrapper: a wrapper visited later
        // sees what an earlier one inserted, and the poll and store analyses of the tables and the
        // field weaver read a value handed to a static call as tested (#1278).
        AsmVisitorWrapper lockOwnerClose = options.collections() || weaveAccesses
                ? LockOwnerCloseWeaver.of(lockHooks()) : null;
        // With field weaving, the one call that runs every coroutine step is woven too, so a field
        // access is known to be a coroutine's and not only its thread's (#1007).
        AsmVisitorWrapper coroutineSteps = weaveFields ? coroutineStepWeaving() : null;
        // ... and kotlinx's start of a coroutine, so a step on a shared worker finds its run even when
        // kotlinx started the coroutine itself (#2205).
        CoroutineStartWeaver coroutineStarts = weaveFields ? coroutineStartWeaving() : null;
        // ... and the handlers of suspend functions, which that step settles: a coroutine that
        // catches its own cancellation and goes on (#2192).
        AsmVisitorWrapper coroutineCatches = weaveFields ? coroutineCatchWeaving() : null;
        // ... and the emit, send and receive calls whose suspensions that step ends (#2194).
        AsmVisitorWrapper kotlinChannels = weaveFields ? kotlinChannelWeaving() : null;
        // Without it, a pooled object used through an ordinary method after it went back (#2207);
        // with fields=true the method's field accesses say so.
        AsmVisitorWrapper pooledUses = weaveFields ? null : PooledUseWeaver.of(TelemetryRegistry.class);
        ElementMatcher.Junction<TypeDescription> typeMatcher = coroutineSteps == null
                ? typeMatcher(options.includes())
                : typeMatcher(options.includes())
                        .or(ElementMatchers.named(CoroutineStepWeaver.BASE_CONTINUATION))
                        .or(ElementMatchers.named(CoroutineStartWeaver.ABSTRACT_COROUTINE));
        ElementMatcher<TypeDescription> includedTypes = typeMatcher(options.includes());
        // One live counter per includes= entry, handed to the library after install so a run can
        // name an entry that wove nothing, a typo or a stale package (#2044).
        List<String> includes = options.includes();
        AtomicIntegerArray includeCounts = new AtomicIntegerArray(includes.size());
        // Without one, every class woven, for a run to say how many are not the test's own (#2352).
        Set<String> wovenAnywhere = weaveFields && includes.isEmpty() ? ConcurrentHashMap.newKeySet() : null;
        if (options.synchronizedMethods()) {
            if (weaveAccesses || options.collections()) {
                // Ahead of Byte Buddy's transformer, so every weaver sees blocks (#2113). One the JVM calls
                // again on a retransformation, as that one is: it then comes after JaCoCo's, which finds the
                // class file it knows, whichever -javaagent: comes first.
                inst.addTransformer(new SynchronizedMethodBlocks((loader, name, modifiers) -> {
                    TypeDescription type = new TypeDescription.Latent(name, modifiers, null, List.of());
                    return !typeIgnore.matches(type) && includedTypes.matches(type)
                            && libraryVisibleFrom(loader, options.collections() || weaveFields, options.debug());
                }), inst.isRetransformClassesSupported());
            } else {
                System.err.println("[ASYNC-TEST-AGENT] synchronizedMethods=true does nothing without fields=true,"
                        + " collections=true or arrays=true, which weave the entry of a synchronized block.");
            }
        }
        builder
                .ignore((typeDescription, classLoader, module, classBeingRedefined, protectionDomain) ->
                        typeIgnore.matches(typeDescription) || bootstrapIgnore.matches(classLoader))
                .type(typeMatcher)
                .transform((b, typeDescription, classLoader, module, protectionDomain) -> {
                    Module wovenModule = module == null ? null : (Module) module.unwrap();
                    if (coroutineSteps != null
                            && CoroutineStepWeaver.BASE_CONTINUATION.equals(typeDescription.getName())) {
                        // The stdlib class gets this call alone, whatever includes= says. The hook
                        // opens a protected method to call it, so a named stdlib module (a module
                        // path) is woven only once it reads the hook and opens that package (#1468).
                        return UpdaterAccess.openCoroutineSteps(inst, classLoader, wovenModule)
                                ? b.visit(coroutineSteps) : b;
                    }
                    // Woven code calls the library by name. A class whose loader cannot find the
                    // library (a plugin host's or a code generator's isolated loader) would fail
                    // with NoClassDefFoundError the first time it ran, so it is left as it is (#1833).
                    if (!libraryVisibleFrom(classLoader, options.collections() || weaveFields, options.debug())) {
                        return b;
                    }
                    DynamicType.Builder<?> started = b;
                    if (coroutineStarts != null
                            && CoroutineStartWeaver.ABSTRACT_COROUTINE.equals(typeDescription.getName())) {
                        UpdaterAccess.letRead(inst, classLoader, wovenModule);
                        if (coroutineStarts.reachableFrom(wovenModule)) {
                            started = b.visit(coroutineStarts);
                        }
                        if (!includedTypes.matches(typeDescription)) {
                            return started; // the start alone, unless includes= names kotlinx too
                        }
                    }
                    countInclude(includes, includeCounts, typeDescription.getName());
                    if (wovenAnywhere != null) {
                        wovenAnywhere.add(typeDescription.getName());
                    }
                    // Before any woven call site of this class can run: it resolves updaters (with
                    // field weaving) and lock owners in the library copy its own loader reaches,
                    // which may not be ours (#659, #855), and a named module needs a read edge to
                    // link to it at all: the JVM's own edge for a transformed class reaches only our
                    // loader's unnamed module (#668, #862).
                    UpdaterAccess.openTo(inst, classLoader, wovenModule, weaveFields, options.collections());
                    // The accessor Advice is the default mode's whole story and must stand down
                    // when field instructions are woven: a getter's body contains the GETFIELD,
                    // so with fields=true the Advice reported every accessor-shaped method a
                    // second time, with no receiver identity, no volatile flag and no enclosing
                    // monitor. That weaker duplicate re-merged every instance of a field under
                    // one identity-0 key and is exactly why Guava's cache entries kept a finding
                    // that the per-instance stream had already cleared.
                    DynamicType.Builder<?> first = lockOwnerClose == null ? started : started.visit(lockOwnerClose);
                    DynamicType.Builder<?> woven = weaveFields
                            ? first.visit(fieldWeaving()).visit(coroutineCatches).visit(kotlinChannels)
                            : first.visit(Advice.to(ReadAccessAdvice.class)
                                             .on(ElementMatchers.isGetter()))
                               .visit(Advice.to(WriteAccessAdvice.class)
                                             .on(ElementMatchers.isSetter()));
                    if (pooledUses != null) {
                        woven = woven.visit(pooledUses);
                    }
                    // Direct field instructions are opt-in: they make a bare count++ observable,
                    // which accessor weaving structurally cannot do, at the cost of instrumenting
                    // every field access in every matched class.
                    // Monitor instructions come along whenever anything is being recorded: they
                    // are what separates a guarded access from a racing one. Field instructions
                    // are the part fields=true actually buys.
                    if (!weaveFields && (!collectionSubstitutions.isEmpty() || options.arrays())) {
                        woven = woven.visit(FieldAccessWeaver.visitor(false));
                    } else if (!weaveFields) {
                        // The default mode still sees a commons-pool2 hand-off: an object a pool
                        // lends to one thread after another is not a race (#2057).
                        // FieldAccessWeaver weaves the same calls wherever it runs.
                        woven = woven.visit(PoolHandOffWeaver.INSTANCE);
                        // ... and a synchronized (owner.field) entry, so a lock field reassigned
                        // under its users is reported without fields=true (#1976).
                        woven = woven.visit(MonitorFieldWeaver.INSTANCE);
                    }
                    // Array element loads and stores, opt-in like fields and more frequent still
                    // (#1250): a counter moved from a field into an int[] is judged per element.
                    if (options.arrays()) {
                        woven = woven.visit(ArrayAccessWeaver.visitor());
                    }
                    // Collection calls are opt-in for the same reason and answer a different blind
                    // spot: a class that keeps its state in a HashMap writes nothing of its own,
                    // so field weaving sees a correct class racing and reports nothing at all.
                    for (AsmVisitorWrapper substitution : collectionSubstitutions) {
                        // Every constructor of the class calls the construction hooks, so a named
                        // module that cannot read the library would fail to build anything (#791).
                        if (substitution instanceof ConstructionWeaver construction
                                && !construction.reachableFrom(wovenModule)) {
                            continue;
                        }
                        // The same for the calls the interrupt handler weaver inserts.
                        if (substitution instanceof InterruptHandlerWeaver handlers
                                && !handlers.reachableFrom(wovenModule)) {
                            continue;
                        }
                        // The monitor table reads a superclass's waits through this loader when the
                        // subclass is woven first, as it always is at load (#1607).
                        woven = woven.visit(CollectionAccessWeaver.forLoader(substitution, classLoader));
                    }
                    for (AsmVisitorWrapper lockCalls : lockSubstitutions) {
                        woven = woven.visit(CollectionAccessWeaver.forLoader(lockCalls, classLoader));
                    }
                    return woven;
                })
                .installOn(inst);

        // Only now: the library reads a missing setDaemon decision as a finding once the thread
        // table is woven (#731), and saying so before the transformer exists would turn every
        // thread that inherited a daemon flag into one.
        if (!collectionSubstitutions.isEmpty()) {
            announceWeaving("threadWeavingInstalled", "Thread weaving is installed but the library could not be"
                    + " told; daemon-hygiene detectors keep reading the inherited daemon flag.");
        } else if (!lockSubstitutions.isEmpty()) {
            announceWeaving("lockWeavingInstalled", "Lock weaving is installed but the library could not be told;"
                    + " findings keep saying that the agent did not see java.util.concurrent locks.");
        }
        TelemetryRegistry.agentInstalled(weaveFields, options.collections());
        if (!includes.isEmpty()) {
            TelemetryRegistry.includesWoven(includes, prefix -> includeCounts.get(includes.indexOf(prefix)));
        }
        try {
            TelemetryRegistry.agentAttachedWith(agentArgs); // last: a report line, worth no failed install (#2047)
            if (codeSwitch[0] != null) {
                WovenCode.switchedBy(codeSwitch[0]); // for uninstrumentedRounds (#2334)
            }
            if (wovenAnywhere != null) {
                WovenCode.namedBy(() -> wovenAnywhere); // includes= did not choose the classes (#2352)
            }
        } catch (NoSuchMethodError | NoClassDefFoundError olderLibrary) { // NOPMD - before 1.17.0 it has neither
            // The transformer is in; failing here would release the gate and let a second one in.
        }

        // Say which already-loaded classes the transformer was never handed. Nothing above can
        // report them: Byte Buddy calls a listener for a type it wove, ignored or failed on, and
        // calls nothing at all for one it never saw, which is why #321 stayed invisible through
        // an afternoon of otherwise healthy logs. Prints nothing when the set is empty, which is
        // the expected outcome now that discovery reiterates.
        if (discovery != null) {
            AttachCoverageReport.report(
                    AttachCoverageReport.unconsulted(inst, discovery.consulted(),
                            typeIgnore, typeMatcher(options.includes())),
                    options.debug());
        }
    }

    /** Whether each class loader seen so far finds the library; weak, so a discarded loader is not kept. */
    private static final Map<ClassLoader, Boolean> LIBRARY_VISIBLE =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** Set once the first loader that cannot see the library has been reported. */
    private static final AtomicBoolean UNWOVEN_LOADER_REPORTED = new AtomicBoolean(false);

    /**
     * {@return whether {@code loader} finds the library classes woven code calls} {@code
     * TelemetryRegistry} is called by every weaver, and with collection or field weaving the hook
     * classes in the library's root package are called too.
     *
     * <p>A loader that answers no is a plugin host's or a code generator's, isolated from the
     * application class path on purpose (Apache Paimon's {@code ComponentClassLoader}, #1833).
     * Its classes stay unwoven: their accesses go unrecorded, which is a gap, where woven they
     * failed with {@code NoClassDefFoundError}, which read as a bug in the program under test.
     * The first such loader is reported on {@code System.err}, and every one with {@code
     * debug=true}. Each loader is asked once.
     *
     * @param loader      the loader of a class about to be woven, never the bootstrap loader
     * @param rootHooks   whether woven code calls hook classes of the library's root package
     * @param debug       whether to report every such loader rather than the first
     */
    static boolean libraryVisibleFrom(ClassLoader loader, boolean rootHooks, boolean debug) {
        Boolean known = LIBRARY_VISIBLE.get(loader);
        if (known != null) {
            return known;
        }
        String missing = null;
        // ClassInitHooks is called from woven static initializers (#1616): missing, they would fail
        // with ExceptionInInitializerError, so a library without it leaves the classes unwoven.
        for (String name : rootHooks
                ? List.of(TelemetryRegistry.class.getName(), ClassInitHooks.class.getName(),
                        ConstructionWeaver.HOOKS)
                : List.of(TelemetryRegistry.class.getName(), ClassInitHooks.class.getName())) {
            try {
                Class.forName(name, false, loader);
            } catch (ClassNotFoundException | LinkageError e) {
                missing = name;
                break;
            }
        }
        LIBRARY_VISIBLE.put(loader, missing == null);
        if (missing != null && (UNWOVEN_LOADER_REPORTED.compareAndSet(false, true) || debug)) {
            System.err.println("[ASYNC-TEST-AGENT] Left the classes of class loader "
                    + loader.getClass().getName()
                    + (loader.getName() == null ? "" : " '" + loader.getName() + "'")
                    + " unwoven: it cannot find " + missing + ", so woven code would fail there"
                    + " with NoClassDefFoundError. Accesses in those classes are not recorded."
                    + (debug ? "" : " Further such loaders are not reported; debug=true lists them."));
        }
        return missing == null;
    }

    /** Adds one to the counter of every {@code includes=} entry {@code typeName} starts with (#2044). */
    private static void countInclude(List<String> includes, AtomicIntegerArray counts, String typeName) {
        for (int i = 0; i < includes.size(); i++) {
            if (typeName.startsWith(includes.get(i))) {
                counts.incrementAndGet(i);
            }
        }
    }

    /**
     * Tells the library what is woven in this JVM, so that the absence of a record means something:
     * {@code threadWeavingInstalled} for the whole collection set, {@code Thread.setDaemon} (#731) and
     * the lock calls in it, {@code lockWeavingInstalled} for the lock calls alone (#1869).
     *
     * <p>A failure is swallowed: the library then reads the daemon flag and words its findings as it
     * does without the agent's word, which reports nothing wrong, and the
     * transformer is already installed, so failing the install here would leave it woven with
     * the at-most-once gate released.
     */
    private static void announceWeaving(String announcement, String ifItFails) {
        try {
            Class.forName(CollectionAccessWeaver.threadHooksClassName(), true,
                            AsyncTestAgent.class.getClassLoader())
                    .getMethod(announcement)
                    .invoke(null);
        } catch (ReflectiveOperationException e) {
            System.err.println("[ASYNC-TEST-AGENT] " + ifItFails + " Cause: " + e);
        }
    }

    /** {@return the two substitution tables {@code fields=true} and {@code arrays=true} need on their own: lock calls and waits} */
    private static List<AsmVisitorWrapper> lockAndWaitSubstitutions() {
        List<AsmVisitorWrapper> both =
                new java.util.ArrayList<>(CollectionAccessWeaver.lockSubstitutions(lockHooks()));
        both.addAll(CollectionAccessWeaver.waitSubstitutions(
                libraryHooks(CollectionAccessWeaver.monitorHooksClassName())));
        return both;
    }

    /** {@return the library's lock hooks} */
    private static Class<?> lockHooks() {
        return libraryHooks(CollectionAccessWeaver.lockHooksClassName());
    }

    /** {@return the library class {@code name}, resolved as {@link #collectionSubstitutions} resolves its own} */
    private static Class<?> libraryHooks(String name) {
        try {
            return Class.forName(name, false, AsyncTestAgent.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(
                    "fields=true, arrays=true and collections=true need " + name
                            + " on the classpath; add the async-test-lib dependency, or drop the"
                            + " option", e);
        }
    }

    /**
     * Resolves the library-side hook class and builds the collection substitutions.
     *
     * <p>The hooks live in {@code async-test-lib}, which the agent does not depend on: the agent
     * jar carries Byte Buddy and nothing of the library, exactly as the module boundary requires.
     * Loading it by name here is the same arrangement the field weaver already has with
     * {@code TelemetryRegistry}, and it fails loudly at install time when the two are not on the
     * same classpath.
     */
    private static List<AsmVisitorWrapper> collectionSubstitutions() {
        try {
            ClassLoader loader = AsyncTestAgent.class.getClassLoader();
            Class<?> hooks = Class.forName(CollectionAccessWeaver.hooksClassName(), false, loader);
            Class<?> lockHooks = Class.forName(CollectionAccessWeaver.lockHooksClassName(), false, loader);
            Class<?> sharedHooks =
                    Class.forName(CollectionAccessWeaver.sharedHooksClassName(), false, loader);
            // Lock weaving rides along with collection weaving rather than being its own option:
            // recording an access without seeing the ReentrantLock that covered it reports correct
            // code, which is the same reason monitor weaving is not separately switchable.
            //
            // Shared-instance weaving rides along for the opposite reason: it cannot report
            // correct code. Its detectors fire only on an instance more than one thread touched,
            // and the three types in that table have no thread-safe subclass a call site could be
            // holding, so there is nothing for a user to switch off.
            List<AsmVisitorWrapper> all = new java.util.ArrayList<>();
            // First, so that all the others put into a compute() is inside its bracket (#2290).
            all.add(ComputeWeaver.of(
                    Class.forName(CollectionAccessWeaver.forkJoinHooksClassName(), false, loader)));
            all.addAll(CollectionAccessWeaver.substitutions(hooks));
            all.addAll(CollectionAccessWeaver.httpHeadersSubstitutions(
                    Class.forName(CollectionAccessWeaver.httpHeadersHooksClassName(), false, loader)));
            all.addAll(CollectionAccessWeaver.lockSubstitutions(lockHooks));
            // File, socket, HTTP, DNS and JDBC calls, for a lock held across blocking I/O (#2185).
            // Ahead of the coordination table on purpose: a later wrapper sees an instruction
            // first, so the piped-stream rows there take a PipedInputStream.read before the
            // InputStream row here could (PipedStreamWeavingTest).
            all.addAll(CollectionAccessWeaver.ioSubstitutions(
                    Class.forName(CollectionAccessWeaver.ioHooksClassName(), false, loader)));
            // A ZipFile's operations and close, for a close racing them (#2180).
            all.addAll(CollectionAccessWeaver.closeSubstitutions(
                    Class.forName(CollectionAccessWeaver.closeHooksClassName(), false, loader)));
            all.addAll(CollectionAccessWeaver.sharedInstanceSubstitutions(sharedHooks));
            all.addAll(CollectionAccessWeaver.concurrencySubstitutions(
                    Class.forName(CollectionAccessWeaver.concurrencyHooksClassName(), false, loader)));
            all.addAll(CollectionAccessWeaver.forkJoinSubstitutions(
                    Class.forName(CollectionAccessWeaver.forkJoinHooksClassName(), false, loader)));
            all.addAll(CollectionAccessWeaver.monitorSubstitutions(
                    Class.forName(CollectionAccessWeaver.monitorHooksClassName(), false, loader)));
            all.addAll(CollectionAccessWeaver.staticSubstitutions(
                    Class.forName(CollectionAccessWeaver.staticHooksClassName(), false, loader)));
            all.addAll(CollectionAccessWeaver.gcSubstitutions(
                    Class.forName(CollectionAccessWeaver.gcHooksClassName(), false, loader)));
            all.addAll(CollectionAccessWeaver.threadSubstitutions(
                    Class.forName(CollectionAccessWeaver.threadHooksClassName(), false, loader)));
            // What a woven constructor call knows and nothing later can read: a LinkedHashMap's
            // order (#807).
            all.add(ConstructionWeaver.of(Class.forName(ConstructionWeaver.HOOKS, false, loader)));
            // A copy of a collection made inside java.util, by a constructor or a copyOf (#2374).
            all.add(CollectionCopyWeaver.of(Class.forName(CollectionCopyWeaver.HOOKS, false, loader)));
            // What the bytecode of an InterruptedException handler says it does with the
            // interrupt, which a test seldom delivers for the handler to run.
            all.add(InterruptHandlerWeaver.of(
                    Class.forName(InterruptHandlerWeaver.HOOKS, false, loader)));
            // A JPA EntityManager or Hibernate Session two threads use at once (#992): matched by
            // name, since neither type may be on the agent's class path.
            all.add(PersistenceHandleWeaver.of(sharedHooks));
            // A Kotlin runBlocking entered inside a coroutine (#1007): matched by name, since
            // kotlinx.coroutines may not be on the agent's class path either.
            all.add(RunBlockingWeaver.of(
                    Class.forName(CollectionAccessWeaver.concurrencyHooksClassName(), false, loader)));
            // A Kotlin coroutine Mutex locked again by the coroutine holding it (#1007): matched
            // by name and descriptor, for the same reason.
            all.add(KotlinMutexWeaver.of(
                    Class.forName(CollectionAccessWeaver.concurrencyHooksClassName(), false, loader)));
            // A Kotlin launch or async whose coroutine outlives the test (#2193): matched by name,
            // for the same reason.
            all.add(CoroutineLaunchWeaver.of(Class.forName(CoroutineCatchWeaver.HOOKS, false, loader)));
            // A JNI call or an FFM downcall on a virtual thread, holding its carrier (#2195): the
            // downcall handle wrapped as it is made, a native call turned into a timed invokedynamic.
            all.add(NativeCallWeaver.of(Class.forName(NativeCallWeaver.HOOKS, false, loader)));
            // An MDC read or write in a task handed over, against its submitter's MDC (#2187):
            // matched by name, since SLF4J may not be on the agent's class path.
            all.add(MdcWeaver.of(Class.forName(MdcWeaver.HOOKS, false, loader)));
            // A ScopedValue bound around a hand-off and read inside the task (#2187): matched by
            // name, since the agent targets Java 21, where ScopedValue is a preview API.
            all.add(ScopedValueWeaver.of(Class.forName(MdcWeaver.HOOKS, false, loader)));
            // A pool's own beforeExecute, afterExecute or rejection handler, handed the caller's
            // task instead of the wrapper a woven execute queues (#1173).
            all.add(PoolTaskWeaver.of(
                    Class.forName(CollectionAccessWeaver.concurrencyHooksClassName(), false, loader)));
            // A TimerTask's run(), on the timer thread the JDK started, attributed to the run
            // whose woven schedule recorded the task (#1351).
            all.add(TimerTaskWeaver.of(
                    Class.forName(CollectionAccessWeaver.concurrencyHooksClassName(), false, loader)));
            // The done() of a FutureTask subclass, which runs beside whoever found the task done (#1307), and
            // the calls by which it, or a thread around it, makes the task done (#2299).
            all.add(FutureTaskDoneWeaver.of(
                    Class.forName(CollectionAccessWeaver.futureTaskHooksClassName(), false, loader)));
            return all;
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(
                    "collections=true needs " + CollectionAccessWeaver.hooksClassName()
                            + " on the classpath; add the async-test-lib dependency, or drop the"
                            + " collections= option", e);
        }
    }

    /**
     * Name prefixes (dotted) of the types instrumentation stays off. The single source for both
     * views of the list: {@link #ignoreMatcher()} skips these types, and
     * {@code FieldAccessWeaver} derives the slash form to skip fields they own. Two hand-kept
     * copies could drift into a class that is transformed while its field owners are skipped,
     * or the reverse (#699).
     *
     * <p>The Byte Buddy entry is assembled at runtime so the Shade plugin's relocation cannot
     * rewrite it: a literal {@code "net.bytebuddy."} would be relocated along with the type
     * references, and the matcher would stop ignoring a consumer's own (unrelocated) Byte Buddy,
     * for example Mockito's. The shaded copy needs no entry of its own: it lives under
     * {@code se.deversity.asynctest.}, which the last prefix already covers.
     *
     * <p>JaCoCo's runtime is loaded after this agent when its {@code -javaagent:} comes second. It instruments this
     * library too, so a hook woven into it was called from inside every hook, and the JVM's {@code main} ended in a
     * {@code StackOverflowError}.
     */
    static final List<String> IGNORED_PREFIXES = List.of(
            "java.", "jdk.", "sun.", "com.sun.",
            String.join(".", "net", "bytebuddy") + ".",
            "org.jacoco.agent.rt.",
            "se.deversity.asynctest.");

    /** What a Kotlin multifile facade part's name carries between facade and part (#1107). */
    private static final String KOTLIN_FACADE_PART = "Kt__";

    /**
     * Builds the type-level ignore matcher used by {@link #premain} to keep
     * instrumentation off the JDK, Byte Buddy, this library, and synthetic types.
     *
     * <p>A type is ignored when its fully-qualified name starts with any of
     * {@code java.}, {@code jdk.}, {@code sun.}, {@code com.sun.},
     * {@code net.bytebuddy.}, {@code org.jacoco.agent.rt.} or {@code se.deversity.asynctest.}, or when the type is
     * {@linkplain ElementMatchers#isSynthetic() synthetic} (for example, a lambda
     * class). A Kotlin multifile facade part, named {@code FacadeKt__Part}, is the one
     * synthetic type kept: the compiler flags it synthetic, but it holds ordinary top-level
     * functions, and ignoring it left kotlinx's {@code newSingleThreadContext} executor
     * unwoven (#1107). {@code premain} additionally ignores bootstrap-loaded types via a class
     * loader matcher; that check is class-loader-scoped and therefore lives at the call
     * site rather than in this type-only matcher.
     *
     * <p>Package-private so it can be unit-tested against {@code TypeDescription}
     * instances without a live {@link Instrumentation} handle.
     *
     * @return an ignore matcher over {@link TypeDescription}
     */
    static ElementMatcher.Junction<TypeDescription> ignoreMatcher() {
        ElementMatcher.Junction<TypeDescription> matcher = ElementMatchers.<TypeDescription>isSynthetic()
                .and(ElementMatchers.not(ElementMatchers.nameContains(KOTLIN_FACADE_PART)));
        for (String prefix : IGNORED_PREFIXES) {
            matcher = matcher.or(ElementMatchers.nameStartsWith(prefix));
        }
        return matcher;
    }

    /**
     * Builds the type-level ignore matcher, extending the built-in {@link #ignoreMatcher()}
     * with any user-supplied {@code excludes=} name prefixes.
     *
     * <p>Each exclude prefix is OR-ed onto the base matcher via
     * {@link ElementMatchers#nameStartsWith(String)}, so a type is ignored when it is
     * caught by the built-in exclusions <em>or</em> by any exclude prefix. An empty list
     * yields exactly the built-in matcher.
     *
     * <p>Package-private so it can be unit-tested without a live {@link Instrumentation}
     * handle.
     *
     * @param excludes user-supplied name prefixes to also ignore (never {@code null})
     * @return an ignore matcher over {@link TypeDescription}
     * @since 1.7.0
     */
    static ElementMatcher.Junction<TypeDescription> ignoreMatcher(List<String> excludes) {
        ElementMatcher.Junction<TypeDescription> matcher = ignoreMatcher();
        for (String prefix : excludes) {
            matcher = matcher.or(ElementMatchers.nameStartsWith(prefix));
        }
        return matcher;
    }

    /**
     * {@return the weaving of kotlinx emit, send, receive, close and cancel calls, with
     * {@code fields=true} (#2194)}, resolved once like the coroutine steps that end their waits.
     */
    private static AsmVisitorWrapper kotlinChannelWeaving() {
        try {
            return KotlinChannelWeaver.of(Class.forName(CoroutineCatchWeaver.HOOKS, false,
                    AsyncTestAgent.class.getClassLoader()));
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("fields=true needs " + CoroutineCatchWeaver.HOOKS, e);
        }
    }

    /**
     * {@return the weaving of suspend functions' handlers, with {@code fields=true} (#2192)}, resolved
     * once like the coroutine steps it relies on.
     */
    private static AsmVisitorWrapper coroutineCatchWeaving() {
        try {
            return CoroutineCatchWeaver.of(Class.forName(CoroutineCatchWeaver.HOOKS, false,
                    AsyncTestAgent.class.getClassLoader()));
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("fields=true needs " + CoroutineCatchWeaver.HOOKS
                    + " on the agent's class path", e);
        }
    }

    /**
     * {@return the coroutine-step weaving applied to kotlin stdlib's {@code BaseContinuationImpl}
     * with {@code fields=true} (#1007)}
     *
     * <p>Resolved once, here, like the collection hooks: a classpath whose library lacks the hook
     * fails while installing, not inside every coroutine.
     */
    private static AsmVisitorWrapper coroutineStepWeaving() {
        try {
            return CoroutineStepWeaver.of(Class.forName("se.deversity.asynctest.AgentCoroutineHooks",
                    false, AsyncTestAgent.class.getClassLoader()));
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("fields=true needs se.deversity.asynctest.AgentCoroutineHooks"
                    + " on the agent's class path", e);
        }
    }

    /**
     * {@return the weaving of kotlinx's {@code AbstractCoroutine.start} with {@code fields=true}
     * (#2205)}, resolved once like the coroutine steps that use what it records.
     */
    private static CoroutineStartWeaver coroutineStartWeaving() {
        try {
            return CoroutineStartWeaver.of(Class.forName(CoroutineCatchWeaver.HOOKS, false,
                    AsyncTestAgent.class.getClassLoader()));
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("fields=true needs " + CoroutineCatchWeaver.HOOKS
                    + " on the agent's class path", e);
        }
    }

    /**
     * {@return the field weaving applied to a matched type with {@code fields=true}}
     *
     * <p>It decides which atomic stores were built from a read on the bytes it is handed, after any
     * earlier transformer, never on a second copy read from the loader (#1191).
     */
    static AsmVisitorWrapper fieldWeaving() {
        return FieldAccessWeaver.visitorAnalysingStores(true);
    }

    /**
     * {@return the Byte Buddy every transformation of the agent is made with}
     *
     * <p>Every weaver visits the class's own methods (the @AICore note lists them) and none
     * overrides or implements one, so the inherited-method graph Byte Buddy compiles before a
     * visitor runs is never read. Building it resolves every supertype's generic signature, and a
     * shaded or minimized library may name a parameterized supertype that no longer matches its
     * declaration: Armeria's shaded Guava failed with MalformedParameterizedTypeException and was
     * left unwoven, with a line on stderr on every start, though the JVM never reads signatures
     * (#1985). Declared methods only describe nothing beyond the class itself.
     *
     * <p>Its class readers drop {@link StrayCodeLabels}, a type annotation range a writer could not
     * write back (#2024), after cutting one an earlier agent already wrote wrapped out of the bytes
     * (#2120), and its class writers take the raised {@link FrameComputeLimits}, so a
     * method weaving grows past 32 KB is woven rather than leaving its class unwoven (#1992).
     */
    static ByteBuddy byteBuddy() {
        return new ByteBuddy()
                .with(MethodGraph.Compiler.ForDeclaredMethods.INSTANCE)
                .with(StrayCodeLabels.reading(AsmClassReader.Factory.Default.IMPLICIT))
                .with(FrameComputeLimits.raising(AsmClassWriter.Factory.Default.IMPLICIT));
    }

    /**
     * Builds the positive type matcher passed to {@code AgentBuilder.type(...)} from the
     * user-supplied {@code includes=} name prefixes.
     *
     * <p>When {@code includes} is empty the matcher is {@link ElementMatchers#any()} —
     * every non-ignored type is a candidate, preserving the default behavior. Otherwise
     * the matcher is the OR of {@link ElementMatchers#nameStartsWith(String)} over each
     * prefix, so only types under one of those prefixes are instrumented.
     *
     * <p>Package-private so it can be unit-tested without a live {@link Instrumentation}
     * handle.
     *
     * @param includes user-supplied name prefixes to instrument (never {@code null})
     * @return a positive type matcher over {@link TypeDescription}
     * @since 1.7.0
     */
    static ElementMatcher.Junction<TypeDescription> typeMatcher(List<String> includes) {
        if (includes.isEmpty()) {
            return ElementMatchers.any();
        }
        ElementMatcher.Junction<TypeDescription> matcher = ElementMatchers.none();
        for (String prefix : includes) {
            matcher = matcher.or(ElementMatchers.nameStartsWith(prefix));
        }
        return matcher;
    }

    /**
     * Byte Buddy {@link AgentBuilder.Listener} that surfaces instrumentation outcomes
     * which would otherwise be swallowed silently.
     *
     * <p>By default (non-debug) it logs a single line to {@code System.err} for each
     * failed transformation, in the format
     * <pre>{@code [ASYNC-TEST-AGENT] Failed to instrument <typeName>: <throwable>}</pre>
     * with the throwable's {@code toString()} only — no stack trace — so that a class the
     * agent could not weave is visible without flooding CI logs.
     *
     * <p>When {@code debug} is {@code true} (via {@code agentArgs=debug=true}) it also
     * logs one line per successfully instrumented type
     * (<pre>{@code [ASYNC-TEST-AGENT] Instrumented <typeName>}</pre>) and appends a full
     * stack trace after each error line.
     *
     * <p>Package-private and constructed with an explicit {@code debug} flag so its
     * behavior can be unit-tested by invoking {@link #onError} / {@link #onTransformation}
     * directly against a swapped-in {@code System.err}.
     *
     * @since 1.7.0
     */
    static final class DiagnosticListener extends AgentBuilder.Listener.Adapter {

        private final boolean debug;

        /**
         * Creates a listener.
         *
         * @param debug {@code true} to also log successful transformations and full error
         *              stack traces; {@code false} for errors-only, one line each
         */
        DiagnosticListener(boolean debug) {
            this.debug = debug;
        }

        /**
         * Logs a one-line diagnostic for a type the agent successfully wove — only when
         * {@code debug} is enabled; a no-op otherwise.
         *
         * @param typeDescription  the instrumented type
         * @param classLoader      the type's class loader (unused)
         * @param module           the type's module (unused)
         * @param loaded           whether the type was already loaded (unused)
         * @param dynamicType      the transformed type (unused)
         */
        @Override
        public void onTransformation(TypeDescription typeDescription, ClassLoader classLoader,
                                     JavaModule module, boolean loaded, DynamicType dynamicType) {
            if (debug) {
                System.err.println("[ASYNC-TEST-AGENT] Instrumented " + typeDescription.getName());
            }
        }

        /**
         * Logs a single-line diagnostic for a type the agent failed to instrument. When
         * {@code debug} is enabled the throwable's full stack trace is appended after the
         * summary line.
         *
         * @param typeName    the fully-qualified name of the type that could not be woven
         * @param classLoader the type's class loader (unused)
         * @param module      the type's module (unused)
         * @param loaded      whether the type was already loaded (unused)
         * @param throwable   the failure raised during instrumentation
         */
        @Override
        public void onError(String typeName, ClassLoader classLoader, JavaModule module,
                            boolean loaded, Throwable throwable) {
            System.err.println("[ASYNC-TEST-AGENT] Failed to instrument " + typeName + ": " + throwable);
            if (debug) {
                throwable.printStackTrace();
            }
        }
    }

    /**
     * Byte Buddy {@link Advice} class injected at the entry of every intercepted
     * <em>getter</em> (read accessor).
     *
     * <p>The {@code @Advice.OnMethodEnter} method executes inline at the call site,
     * not via reflection, so it does not appear in stack traces and incurs minimal
     * overhead after JIT compilation. The identifier is supplied by
     * {@link Advice.Origin @Advice.Origin} as a constant-pool string, and the
     * {@code isWrite} flag is hardcoded to {@code false}, so the prologue allocates
     * nothing per call.
     *
     * @since 1.7.0
     */
    public static final class ReadAccessAdvice {

        private ReadAccessAdvice() {}

        /**
         * Advice prologue for read accessors: records the accessing thread and the
         * combined {@code declaringClass.methodName} identifier as a read access before
         * the original getter body executes.
         *
         * <p>The identifier uses the {@code #t.#m} origin pattern (fully-qualified
         * declaring class name, a literal {@code '.'} separator, then the method name)
         * because Byte Buddy's origin parser rejects a doubled {@code ##} escape.
         *
         * @param identifier fully-qualified {@code declaringClass.methodName} of the
         *                   intercepted getter (compile-time constant)
         * @param receiver   the object the accessor runs on, or {@code null} for a static
         *                   accessor; it keys the access per object, so a bean each thread builds
         *                   for itself is not read as one shared object (#1871)
         */
        @Advice.OnMethodEnter
        public static void enter(@Advice.Origin("#t.#m") String identifier,
                                 @Advice.This(optional = true) Object receiver) {
            TelemetryRegistry.recordAccess(receiver, null,
                    Thread.currentThread().threadId(), identifier, false, false,
                    Integer.MIN_VALUE, false, false);
        }
    }

    /**
     * Byte Buddy {@link Advice} class injected at the entry of every intercepted
     * <em>setter</em> (write accessor).
     *
     * <p>The {@code @Advice.OnMethodEnter} method executes inline at the call site,
     * not via reflection, so it does not appear in stack traces and incurs minimal
     * overhead after JIT compilation. The identifier is supplied by
     * {@link Advice.Origin @Advice.Origin} as a constant-pool string, and the
     * {@code isWrite} flag is hardcoded to {@code true}, so the prologue allocates
     * nothing per call.
     *
     * @since 1.7.0
     */
    public static final class WriteAccessAdvice {

        private WriteAccessAdvice() {}

        /**
         * Advice prologue for write accessors: records the accessing thread and the
         * combined {@code declaringClass.methodName} identifier as a write access before
         * the original setter body executes.
         *
         * <p>The identifier uses the {@code #t.#m} origin pattern (fully-qualified
         * declaring class name, a literal {@code '.'} separator, then the method name)
         * because Byte Buddy's origin parser rejects a doubled {@code ##} escape.
         *
         * @param identifier fully-qualified {@code declaringClass.methodName} of the
         *                   intercepted setter (compile-time constant)
         * @param receiver   the object the accessor runs on, or {@code null} for a static
         *                   accessor; it keys the access per object, so a bean each thread builds
         *                   for itself is not read as one shared object (#1871)
         */
        @Advice.OnMethodEnter
        public static void enter(@Advice.Origin("#t.#m") String identifier,
                                 @Advice.This(optional = true) Object receiver) {
            TelemetryRegistry.recordAccess(receiver, null,
                    Thread.currentThread().threadId(), identifier, true, false,
                    Integer.MIN_VALUE, false, false);
        }
    }

    /**
     * Legacy Byte Buddy {@link Advice} class retained for binary compatibility with 1.6.0.
     *
     * <p>The agent no longer binds this advice: getters and setters are woven with
     * {@link ReadAccessAdvice} and {@link WriteAccessAdvice}, whose single
     * constant-pool {@code @Advice.Origin} identifier keeps the prologue
     * allocation-free. This class remains functional for external code that applied
     * {@code Advice.to(FieldAccessAdvice.class)} against a 1.6.0 artifact.
     *
     * @deprecated since 1.7.0 — use {@link ReadAccessAdvice} / {@link WriteAccessAdvice};
     *             this variant concatenates the identifier on every intercepted call.
     */
    @Deprecated(since = "1.7.0")
    public static final class FieldAccessAdvice {

        private FieldAccessAdvice() {}

        /**
         * Advice prologue: records the accessing thread and target field before
         * the original method body executes.
         *
         * @param className  fully-qualified declaring class name (compile-time constant)
         * @param methodName intercepted method name (compile-time constant)
         * @deprecated since 1.7.0 — see class-level note
         */
        @Deprecated(since = "1.7.0")
        @Advice.OnMethodEnter
        public static void enter(
                @Advice.Origin("#t") String className,
                @Advice.Origin("#m") String methodName) {
            TelemetryRegistry.recordAccess(
                    Thread.currentThread().threadId(), className, methodName);
        }
    }

    /**
     * Says which already-loaded class the JVM refused to re-weave, instead of losing it silently.
     *
     * <p>Retransformation failures do not reach {@link DiagnosticListener}: that one hears about
     * transformation, this one about the {@code retransformClasses} call around it. Paired with
     * {@code BatchReallocator.splitting()}, a failing batch is halved until the offending type
     * stands alone, so the single-type failure logged here names the actual culprit and every
     * other class in the original batch has already been re-woven by then. Intermediate batch
     * failures are the splitting working as intended and are logged only under {@code debug}.
     */
    static final class RetransformDiagnosticListener
            extends AgentBuilder.RedefinitionStrategy.Listener.Adapter {

        private final boolean debug;

        /**
         * Creates a listener.
         *
         * @param debug {@code true} to also log the batches that are about to be split, and full
         *              stack traces; {@code false} for one line per type that could not be
         *              re-woven
         */
        RetransformDiagnosticListener(boolean debug) {
            this.debug = debug;
        }

        /**
         * Reports a failed retransformation batch and leaves the retry to the reallocator.
         *
         * @param index     the batch's index (unused)
         * @param batch     the classes in the failed batch
         * @param throwable the failure the JVM raised
         * @param types     every type the redefinition considered (unused)
         * @return no additional retries; {@code BatchReallocator.splitting()} supplies those
         */
        @Override
        public Iterable<? extends List<Class<?>>> onError(int index, List<Class<?>> batch,
                                                          Throwable throwable,
                                                          List<Class<?>> types) {
            if (batch.size() == 1) {
                System.err.println("[ASYNC-TEST-AGENT] Could not re-weave already-loaded class "
                        + batch.get(0).getName() + ": " + throwable);
            } else if (debug) {
                System.err.println("[ASYNC-TEST-AGENT] Retransformation batch of " + batch.size()
                        + " failed, splitting to isolate the type: " + throwable);
            }
            if (debug) {
                throwable.printStackTrace();
            }
            return List.of();
        }
    }
}
