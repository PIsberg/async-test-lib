package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.vibetags.annotations.AIImmutable;
import se.deversity.vibetags.annotations.AIPerformance;
import se.deversity.vibetags.annotations.AIPublicAPI;

import java.lang.StackWalker.StackFrame;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Captures the first non-framework stack frame for a detector access event so
 * violation reports can point users at the exact source line that produced the
 * issue — instead of just naming threads.
 *
 * <p>Without source attribution, a report like
 * {@code "'sha256' accessed from 2 threads (T1, T2)"} forces the user to grep
 * their codebase for {@code MessageDigest} usage and guess. With attribution,
 * the same report can carry {@code "at MyService.encrypt(MyService.java:42)"},
 * turning a 5-minute hunt into a click.
 *
 * <p>A single {@link StackWalker#walk} call returning at most the first matching
 * frame, which still allocates over 1,100 bytes. Detectors gate the call behind a
 * "first access" check, so the cost is paid once per key rather than per access:
 * per (instance, thread) in {@code SharedMessageDigestDetector}, per field in
 * {@code RaceConditionDetector}. Which call site a key keeps is the first one; a
 * site the key's later accesses reach is not seen (#849).
 */
@AIPerformance(constraint = "Called from detector recordAccess paths; do not allocate when a site is already captured for a given key.")
public final class SiteCapture {

    /**
     * How a report line that says where a finding's object was used starts, after its indent
     * (#1721). A baseline does not compare such a line, since the place can differ from run to run,
     * and the one-line console form repeats it.
     *
     * @since 1.15.1
     */
    public static final String REPORT_LINE = "accessed at: ";

    private static final StackWalker WALKER =
            StackWalker.getInstance(Set.of(), 8);

    /**
     * Packages / classnames whose frames are skipped when looking for the user
     * caller. Deliberately narrower than "everything under se.deversity.asynctest":
     * we keep frames in that package that belong to user test classes (which
     * happens to be where our own fixtures live too).
     */
    private static final String[] FRAMEWORK_PREFIXES = {
            "se.deversity.asynctest.runner.",
            "se.deversity.asynctest.extension.",
            "se.deversity.asynctest.benchmark.",
            "se.deversity.common.license.",
            "java.lang.reflect.",
            "jdk.internal.reflect.",
            "sun.reflect.",
            "jdk.proxy",
            "java.util.concurrent.",
            "java.util.ArrayList",
            "java.lang.Thread",
            "org.junit.",
            "org.gradle.",
            "worker.org.gradle.",
    };

    /** Class-name suffixes flagged as framework detector/validator/monitor code. */
    private static final String[] FRAMEWORK_SUFFIXES = {
            "Detector",
            "Monitor",
            "Validator",
            "SiteCapture",
    };

    /**
     * The package and name prefix of the library's agent hooks, {@code AgentSharedInstanceHooks}
     * and its siblings. A woven call site reaches a detector through one of them, so without this
     * rule the report named the hook's line instead of the user's (#853).
     */
    private static final String AGENT_HOOKS_PREFIX = "se.deversity.asynctest.Agent";

    /** Name suffix that, with {@link #AGENT_HOOKS_PREFIX}, marks a hook rather than a test of one. */
    private static final String AGENT_HOOKS_SUFFIX = "Hooks";

    /**
     * The library classes under another name that a woven call enters, or that make the user's own call for it, with
     * their nested classes. A test of one is a user frame, and so is a user's class with a similar name.
     */
    private static final String[] HOOK_CLASSES = {
            "se.deversity.asynctest.telemetry.TelemetryRegistry",
            "se.deversity.asynctest.telemetry.HandleSites", "se.deversity.asynctest.telemetry.NumberSwaps",
            "se.deversity.asynctest.telemetry.ReferenceSwaps",
            "se.deversity.asynctest.telemetry.PublishingUpdates",
            "se.deversity.asynctest.telemetry.FieldEvents", "se.deversity.asynctest.telemetry.HandOffEvents",
            "se.deversity.asynctest.MapWalkHooks",
            "se.deversity.asynctest.BlockingPlaces",
            "se.deversity.asynctest.LentPipeline",
            "se.deversity.asynctest.ReceivingIterators",
            "se.deversity.asynctest.EndedPools",
            "se.deversity.asynctest.FutureTaskRuns",
            "se.deversity.asynctest.Interrupts",
            "se.deversity.asynctest.UnwrappingTaskQueue",
    };

    /** Helpers that detectors capture a place through, skipped as the {@link #HOOK_CLASSES} are (#1727). */
    private static final String[] FRAMEWORK_CLASSES = {
            "se.deversity.asynctest.diagnostics.AccessSites",
            "se.deversity.asynctest.diagnostics.HeldLocks",
            "se.deversity.asynctest.diagnostics.LostStopFlags",
            "se.deversity.asynctest.diagnostics.SiteCapture",
            "se.deversity.asynctest.diagnostics.StaleWriteBack",
            "se.deversity.asynctest.diagnostics.SnapshotThenClear",
            "se.deversity.asynctest.telemetry.ControlledSchedule", "se.deversity.asynctest.telemetry.Turns",
            "se.deversity.asynctest.AsyncTestContext",
    };

    private SiteCapture() {}

    /**
     * Returns the first stack frame outside the framework / JDK reflection /
     * JUnit, or {@link Optional#empty()} if none could be identified (rare).
     *
     * @return the first stack frame in user code, or empty when none could be attributed
     */
    public static Optional<Site> capture() {
        return WALKER.walk(stream -> stream
                .filter(SiteCapture::isUserFrame)
                .findFirst()
                .map(Site::of));
    }

    private static boolean isUserFrame(StackFrame f) {
        return !isFrameworkClass(f.getClassName());
    }

    /** Whether a class of thread or exception leaves {@code getStackTrace()} to the JDK. */
    private static final ClassValue<Boolean> TRACED_BY_THE_JDK = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("getStackTrace").getDeclaringClass().getClassLoader() == null;
            } catch (NoSuchMethodException e) {
                return false;
            }
        }
    };

    /** {@return whether {@code type} leaves {@code getStackTrace()} to the JDK} One of the program's own may throw (#2295). */
    static boolean isTracedByTheJdk(Class<?> type) {
        return TRACED_BY_THE_JDK.get(type);
    }

    /**
     * {@return where {@code thread} is, as {@link Thread#getStackTrace()} says, or no frame once it ended}
     *
     * <p>Ask this, not the thread: one of the program's own class may have a {@code getStackTrace()} of its own, and one
     * that throws made a hook throw into a correct body (#2367). Such a thread's stack is read from the JVM.
     *
     * @param thread the thread to ask for, which may be the calling one
     * @since 1.18.0
     */
    @SuppressWarnings("ReferenceEquality") // this very thread
    public static StackTraceElement[] stackOf(Thread thread) {
        if (isTracedByTheJdk(thread.getClass())) {
            return thread.getStackTrace();
        }
        if (thread == Thread.currentThread()) { // NOPMD CompareObjectsWithEquals - identity
            return new Throwable().getStackTrace();
        }
        ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(thread.threadId(), Integer.MAX_VALUE);
        return info == null ? new StackTraceElement[0] : info.getStackTrace();
    }

    /**
     * {@return the live platform threads}
     *
     * <p>Ask this, not {@link Thread#getAllStackTraces()}: that puts the threads in a map, so it calls {@code hashCode()} on each,
     * and one of the program's own class may throw there, or wait (#2383).
     */
    static List<Thread> livePlatformThreads() {
        ThreadGroup root = Thread.currentThread().getThreadGroup();
        for (ThreadGroup above = root; above != null; above = above.getParent()) {
            root = above;
        }
        Thread[] live = new Thread[root.activeCount() + 16];
        int count = root.enumerate(live);
        while (count == live.length) { // more may have started, and those that do not fit are left out
            live = new Thread[2 * live.length];
            count = root.enumerate(live);
        }
        return List.of(Arrays.copyOf(live, count));
    }

    /**
     * {@return where each live platform thread is, the calling one left out} For the same reason read from the JVM.
     */
    static List<ThreadInfo> otherPlatformThreads() {
        long own = Thread.currentThread().threadId();
        return Arrays.stream(ManagementFactory.getThreadMXBean().dumpAllThreads(false, false))
                .filter(thread -> thread.getThreadId() != own).toList();
    }

    /**
     * {@return up to {@code max} frames of {@code trace}, from its first user frame on}
     *
     * <p>The one rule for a detector that prints a captured stack (#858). Skipping a fixed number
     * of frames was right only for a direct call: on the agent path the hook and the detector's
     * own overloads sit in between, and the first line printed was {@code AgentSleepHooks}.
     *
     * @param trace a stack captured with {@link Thread#getStackTrace()}, or {@code null}
     * @param max   the most frames to return
     */
    static List<StackTraceElement> userFrames(StackTraceElement @Nullable [] trace,
                                              int max) {
        if (trace == null) {
            return List.of();
        }
        for (int i = 0; i < trace.length; i++) {
            if (!isFrameworkClass(trace[i].getClassName())) {
                return Arrays.asList(trace).subList(i, Math.min(trace.length, i + max));
            }
        }
        return List.of();
    }

    /**
     * {@return the first user frame of {@code trace}, or {@code null} when there is none}
     *
     * @param trace a stack captured with {@link Thread#getStackTrace()}
     */
    static @Nullable StackTraceElement firstUserFrame(StackTraceElement[] trace) {
        List<StackTraceElement> first = userFrames(trace, 1);
        return first.isEmpty() ? null : first.get(0);
    }

    /**
     * Whether a frame in {@code cls} is skipped when looking for the user caller.
     *
     * @param cls the frame's binary class name, as {@link StackFrame#getClassName()} gives it
     * @return true when the frame belongs to the library, the JDK or a test framework
     */
    static boolean isFrameworkClass(String cls) {
        for (String prefix : FRAMEWORK_PREFIXES) {
            if (cls.startsWith(prefix)) return true;
        }
        if (isWovenHook(cls) || isOneOf(FRAMEWORK_CLASSES, cls)) return true;
        // Detectors live in the diagnostics package and have a known set of
        // class-name suffixes. We must not surface a detector's own frame as
        // the "user site" of an access it recorded. A class nested in one, such
        // as ThreadLeakDetector$ThreadState capturing its creation stack, is the
        // detector too (#858).
        int lastDot = cls.lastIndexOf('.');
        int nested = cls.indexOf('$', lastDot + 1);
        int outerEnd = nested < 0 ? cls.length() : nested;
        for (String suffix : FRAMEWORK_SUFFIXES) {
            if (endsWithSuffix(cls, cls.length(), suffix, lastDot)
                    || endsWithSuffix(cls, outerEnd, suffix, lastDot)) return true;
        }
        return false;
    }

    /**
     * {@return whether {@code cls} is what a woven call runs instead of the user's, or nested in it} A call that blocks
     * there is the user's own, made for them.
     */
    static boolean isWovenHook(String cls) {
        return isAgentHook(cls) || isOneOf(HOOK_CLASSES, cls);
    }

    /** {@return whether {@code cls} is one of {@code names} or nested in one}; allocates nothing */
    private static boolean isOneOf(String[] names, String cls) {
        for (String name : names) {
            if (cls.startsWith(name) && (cls.length() == name.length() || cls.charAt(name.length()) == '$')) {
                return true;
            }
        }
        return false;
    }

    /** {@return whether {@code cls} up to {@code end} ends in {@code suffix} after {@code lastDot}}; allocates nothing */
    private static boolean endsWithSuffix(String cls, int end, String suffix, int lastDot) {
        int start = end - suffix.length();
        return start > lastDot && cls.startsWith(suffix, start);
    }

    /**
     * A top-level {@code Agent*Hooks} class of the library's root package, or a class nested in
     * one. The prefix alone would be wider than the hooks: this package also holds the library's
     * own tests ({@code AgentSharedInstanceHooksTest}), whose frames are the caller a site test
     * expects. Allocates nothing, since it runs once per frame of every walk.
     */
    private static boolean isAgentHook(String cls) {
        int start = AGENT_HOOKS_PREFIX.length();
        if (!cls.startsWith(AGENT_HOOKS_PREFIX) || cls.indexOf('.', start) >= 0) {
            return false;
        }
        int nested = cls.indexOf('$', start);
        int end = nested < 0 ? cls.length() : nested;
        return cls.startsWith(AGENT_HOOKS_SUFFIX, end - AGENT_HOOKS_SUFFIX.length());
    }

    /**
     * Immutable record of a captured caller frame. Equality is by (class, line) so
     * a {@code Set<Site>} natively deduplicates repeat accesses from the same line.
     *
     * @param className  fully-qualified name of the class the frame is in
     * @param methodName name of the method the frame is in
     * @param fileName   source file the frame came from
     * @param lineNumber line within {@code fileName}, and part of the equality contract
     */
    @AIPublicAPI
    @AIImmutable(note = "Java record — fields are final by language; types are all primitives or String.")
    public record Site(String className, String methodName, String fileName, int lineNumber) {

        /**
         * Compact constructor.
         *
         * @throws NullPointerException if className or methodName is null
         */
        public Site {
            Objects.requireNonNull(className);
            Objects.requireNonNull(methodName);
        }

        static Site of(StackFrame f) {
            return new Site(f.getClassName(), f.getMethodName(),
                    f.getFileName() != null ? f.getFileName() : "Unknown",
                    f.getLineNumber());
        }

        static Site of(StackTraceElement e) {
            return new Site(e.getClassName(), e.getMethodName(),
                    e.getFileName() != null ? e.getFileName() : "Unknown",
                    e.getLineNumber());
        }

        /**
         * Human-readable {@code Class.method(File.java:42)} form.
         *
         * @return the site rendered as {@code Class.method(File:line)} for the report
         */
        public String render() {
            String shortClass = className.contains(".")
                    ? className.substring(className.lastIndexOf('.') + 1)
                    : className;
            if (!shortClass.equals(className)) {
                rememberShortened(shortClass, fileName, className);
            }
            return shortClass + "." + methodName + "(" + fileName + ":" + lineNumber + ")";
        }
    }

    /** How many shortened names {@link #qualifiedNameOf} can resolve; past it, sites stay short. */
    private static final int MAX_SHORTENED = 4096;

    /** Marks a short name two different classes rendered, which no lookup may then guess at. */
    private static final String AMBIGUOUS = "";

    /** Short class name and file, as {@link Site#render()} printed them, to the class they came from. */
    private static final java.util.concurrent.ConcurrentMap<String, String> SHORTENED =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static void rememberShortened(String shortClass, String fileName, String className) {
        String key = shortClass + '/' + fileName;
        // One atomic step either way: a second class under the same short name makes it ambiguous.
        if (SHORTENED.size() < MAX_SHORTENED) {
            SHORTENED.merge(key, className, (known, mine) -> known.equals(mine) ? known : AMBIGUOUS);
        } else {
            SHORTENED.computeIfPresent(key, (k, known) -> known.equals(className) ? known : AMBIGUOUS);
        }
    }

    /** Test-only: forgets every remembered short name, for a test that fills the map to its cap. */
    static void forgetShortenedNames() {
        SHORTENED.clear();
    }

    /**
     * {@return the fully qualified class a report rendered as {@code shortClass} from
     * {@code fileName}, or {@code null} when this JVM rendered no such site or two classes share
     * the short name} A report prints its sites in short form, and a site parsed back from that
     * text for SARIF then lacked the package path GitHub needs to place it on a file (#1593).
     *
     * @param shortClass the class name as printed, without its package
     * @param fileName   the source file the site printed
     * @since 1.15.0
     */
    public static @Nullable String qualifiedNameOf(String shortClass, String fileName) {
        String known = SHORTENED.get(shortClass + '/' + fileName);
        return known == null || known.isEmpty() ? null : known;
    }
}
