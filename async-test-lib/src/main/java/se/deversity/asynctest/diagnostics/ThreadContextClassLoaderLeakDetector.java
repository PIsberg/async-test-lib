package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Reports a task that leaves the context class loader of a reused thread changed (#2326).
 *
 * <p>{@code Thread.setContextClassLoader} is a setting of the thread, not of the task. On a pool the thread
 * goes on to the next task with it: {@code ServiceLoader}, JDBC, JNDI, XML and logging look their
 * implementations up in a class loader the next task never asked for. The thread also keeps that class
 * loader, and with it every class it loaded, for as long as the pool lives.
 *
 * <p>The class loader is read from the thread before a task and after it, whether it returned or threw, and
 * the two are compared by identity. So a task that puts the old one back in a {@code finally} is silent, and
 * nothing is inferred. What counts as a task:
 * <ul>
 *   <li>the body of the test, on each worker in each round. This needs no agent;</li>
 *   <li>with the agent, a task given to an executor. On a {@code ThreadPoolExecutor}, a
 *       {@code ScheduledThreadPoolExecutor} or a {@code ForkJoinPool} of its own the thread is known to be
 *       used again. On any other executor, and on the common pool, which clears the setting between
 *       tasks on some JDKs, it is reported once a later task began with it.</li>
 * </ul>
 *
 * <p>With the agent, a class loader set on another thread that is running is looked at as well (#2346). The task it falls into did
 * nothing, and is not named for it. The call is, once a later task begins on that thread with the loader still there. A thread
 * that has not started yet, as in a {@code ThreadFactory}, is being set up, and is left alone.
 *
 * <p>Usage, around a task of your own in an {@code @AsyncTest(includes = DetectorType.THREAD_CONTEXT_CLASSLOADER_LEAK)}:
 * <pre>{@code
 * var detector = AsyncTestContext.threadContextClassLoaderLeakDetector();
 * detector.recordTaskStart();
 * try {
 *     plugin.run();
 * } finally {
 *     detector.recordTaskEnd();
 * }
 * }</pre>
 *
 * @since 1.17.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER, note = "The tasks a thread is inside of are a linked stack in a ThreadLocal, so each is touched only by its own thread. What was left behind is kept in ConcurrentHashMaps, by name and identity hash: a reference to the class loader would be the very leak this reports.")
@AITestDriven(testLocation = "src/test/java/se/deversity/asynctest/diagnostics/ThreadContextClassLoaderLeakDetectorTest.java", framework = {AITestDriven.Framework.JUNIT_5}, coverageGoal = 80)
public final class ThreadContextClassLoaderLeakDetector {

    private static final String REMEDY = "keep the old one and put it back in a finally: ClassLoader before = "
            + "thread.getContextClassLoader(); thread.setContextClassLoader(plugin); try { work(); } finally { "
            + "thread.setContextClassLoader(before); }";

    /** At most this many findings, and threads with something left behind, are kept. */
    private static final int MAX_KEPT = 256;

    /** The task the calling thread is inside of, the innermost one. */
    private static final ThreadLocal<Running> NOW = new ThreadLocal<>();

    /**
     * One finding: which task, where it made the change, and to what. The first task of a kind may find another loader.
     *
     * @param setBy the thread that set it on another one, empty when the task set it on its own
     */
    record Leak(String task, String place, String after, String setBy) {
    }

    /** What the first one found, how often it was seen, and where last. */
    private static final class Seen {
        final String before;
        final LongAdder times = new LongAdder();
        volatile String thread = "";
        volatile SiteCapture.@Nullable Site site;

        Seen(String before) {
            this.before = before;
        }
    }

    /** What a task left on a thread that may never run another. */
    private record Left(Leak leak, String before, int loader, SiteCapture.@Nullable Site site) {
    }

    /** What another thread set on a running one: the loaders before the first such call and after the last, by identity hash. */
    private record FromOutside(Leak leak, String before, int original, int loader, SiteCapture.@Nullable Site site) {
    }

    /** One task under way. */
    private static final class Running {
        final ThreadContextClassLoaderLeakDetector detector;
        final @Nullable Running outer;
        final @Nullable Object task;
        final boolean threadIsReused;
        final @Nullable ClassLoader before;

        /** The last woven call in the task that set the class loader of its own thread. */
        SiteCapture.@Nullable Site setAt;

        /** Whether a task run inside this one left another class loader, which is reported as that one's, and which. */
        boolean innerLeftOne;
        @Nullable ClassLoader leftByInner;

        Running(ThreadContextClassLoaderLeakDetector detector, @Nullable Running outer, @Nullable Object task,
                boolean threadIsReused, @Nullable ClassLoader before) {
            this.detector = detector;
            this.outer = outer;
            this.task = task;
            this.threadIsReused = threadIsReused;
            this.before = before;
        }
    }

    private final Map<Leak, Seen> leaks = new ConcurrentHashMap<>();
    private final Map<Long, Left> left = new ConcurrentHashMap<>();
    private final Map<Long, FromOutside> fromOutside = new ConcurrentHashMap<>();

    /** Records that a task begins on the calling thread, which will run others. Pair with {@link #recordTaskEnd}. */
    public void recordTaskStart() {
        taskStarts(null, true);
    }

    /** Records that the task begun last on the calling thread is over; call it in a {@code finally}. */
    public void recordTaskEnd() {
        taskEnds();
    }

    /**
     * Takes a task that begins on the calling thread.
     *
     * @param task           the task, for its name in the report; {@code null} for a task recorded by hand
     * @param threadIsReused whether the thread is known to run other tasks after this one
     */
    @API(status = Status.INTERNAL)
    public void taskStarts(@Nullable Object task, boolean threadIsReused) {
        Thread me = Thread.currentThread();
        ClassLoader loader = me.getContextClassLoader();
        Left found = left.isEmpty() ? null : left.remove(me.threadId());
        if (found != null && loader != null && found.loader == System.identityHashCode(loader)) {
            keep(found.leak, found.before, me, found.site);
        }
        Running outer = NOW.get();
        FromOutside set = outer == null ? setFromOutside(me, loader) : null;
        if (set != null) {
            keep(set.leak, set.before, me, set.site);
        }
        NOW.set(new Running(this, outer, task, threadIsReused || outer != null, loader));
    }

    /** Takes the end of the task that {@link #taskStarts} began on the calling thread. */
    @API(status = Status.INTERNAL)
    @SuppressWarnings("ReferenceEquality") // the very class loader, and this very detector
    public void taskEnds() {
        Running ended = NOW.get();
        if (ended == null || ended.detector != this) { // NOPMD CompareObjectsWithEquals - identity
            return;
        }
        Running outer = ended.outer;
        if (outer == null) {
            NOW.remove();
        } else {
            NOW.set(outer);
        }
        Thread me = Thread.currentThread();
        ClassLoader after = me.getContextClassLoader();
        if (after == ended.before) { // NOPMD CompareObjectsWithEquals - identity
            return;
        }
        if (outer != null) {
            outer.innerLeftOne = true;
            outer.leftByInner = after;
        }
        if (ended.innerLeftOne && after == ended.leftByInner) { // NOPMD CompareObjectsWithEquals - identity
            return;
        }
        if (setFromOutside(me, after) != null) {
            return;
        }
        SiteCapture.Site site = ended.setAt;
        Leak leak = new Leak(nameOf(ended.task), site == null ? "" : site.render(), describe(after), "");
        String before = describe(ended.before);
        if (ended.threadIsReused) {
            keep(leak, before, me, site);
        } else if (left.size() < MAX_KEPT) {
            left.put(me.threadId(), new Left(leak, before, System.identityHashCode(after), site));
        }
    }

    /** The body of the test is over on the calling thread, and with it whatever was begun in it and never ended. */
    @API(status = Status.INTERNAL)
    public static void bodyEnds() {
        for (Running now = NOW.get(); now != null; now = NOW.get()) {
            now.detector.taskEnds();
        }
    }

    /** A woven call set the context class loader of the calling thread. */
    @API(status = Status.INTERNAL)
    public static void loaderSet() {
        Running now = NOW.get();
        if (now != null) {
            now.setAt = SiteCapture.capture().orElse(null);
            now.detector.fromOutside.remove(Thread.currentThread().threadId()); // from here on it is the task's
        }
    }

    /**
     * Takes a woven call that is about to set the context class loader of another thread, which is running.
     *
     * @param target the thread
     * @param loader what it is about to get
     */
    @API(status = Status.INTERNAL)
    public void loaderSetOn(Thread target, @Nullable ClassLoader loader) {
        ClassLoader before = target.getContextClassLoader();
        SiteCapture.Site site = SiteCapture.capture().orElse(null);
        Leak leak = new Leak("", site == null ? "" : site.render(), describe(loader), Thread.currentThread().getName());
        int to = System.identityHashCode(loader);
        fromOutside.compute(target.threadId(), (id, earlier) -> {
            int original = earlier == null ? System.identityHashCode(before) : earlier.original;
            if (to == original || (earlier == null && fromOutside.size() >= MAX_KEPT)) {
                return null; // put back, or one more than is kept
            }
            return new FromOutside(leak, earlier == null ? describe(before) : earlier.before, original, to, site);
        });
    }

    /** {@return the call that set {@code loader} on {@code thread} from another one, or {@code null}} */
    private @Nullable FromOutside setFromOutside(Thread thread, @Nullable ClassLoader loader) {
        FromOutside set = fromOutside.isEmpty() ? null : fromOutside.get(thread.threadId());
        return set != null && set.loader == System.identityHashCode(loader) ? set : null;
    }

    private void keep(Leak leak, String before, Thread thread, SiteCapture.@Nullable Site site) {
        Seen seen = leaks.get(leak);
        if (seen == null) {
            if (leaks.size() >= MAX_KEPT) {
                return;
            }
            seen = leaks.computeIfAbsent(leak, first -> new Seen(before));
        }
        seen.times.increment();
        seen.thread = thread.getName();
        seen.site = site;
    }

    /** {@return what the report calls {@code task}, the same for every instance of it} */
    private static String nameOf(@Nullable Object task) {
        if (task == null) {
            return "A task";
        }
        if (task instanceof String name) {
            return name;
        }
        return "A task (" + FunctionNames.of(task) + ")";
    }

    /** {@return the class of {@code loader} and the name it goes by, if it has one} */
    private static String describe(@Nullable ClassLoader loader) {
        if (loader == null) {
            return "none";
        }
        String type = loader.getClass().getName();
        String simple = type.substring(type.lastIndexOf('.') + 1);
        String name = loader.getName();
        return name == null ? simple : simple + " '" + name + "'";
    }

    /**
     * Judges the tasks recorded during the run.
     *
     * @return the tasks that left a reused thread with another context class loader than they found
     */
    public Report analyze() {
        Report r = new Report();
        leaks.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.comparing(Leak::toString)))
                .forEach(entry -> add(r, entry.getKey(), entry.getValue()));
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    private static void add(Report r, Leak leak, Seen seen) {
        long times = seen.times.sum();
        SiteCapture.Site site = seen.site;
        if (!leak.setBy.isEmpty()) {
            addFromOutside(r, leak, seen, times, site);
            return;
        }
        String message = String.format("%s left the context class loader of its thread changed (%d time%s, last on '%s'): "
                        + "it was %s, and is %s%s. Whatever runs next on that thread looks up its services and "
                        + "resources there, and the thread keeps that loader's classes alive.",
                leak.task, times, times == 1 ? "" : "s", seen.thread, seen.before, leak.after,
                leak.place.isEmpty() ? "" : " since " + leak.place);
        r.violations.add(message);
        r.structuredViolations.add(new Violation("ThreadContextClassLoaderLeak", IssueSeverity.HIGH, message,
                site == null ? List.of() : List.of(site),
                Map.of("task", leak.task, "before", seen.before, "after", leak.after, "times", times,
                        "thread", seen.thread, "location", leak.place),
                Instant.now()));
    }

    private static void addFromOutside(Report r, Leak leak, Seen seen, long times, SiteCapture.@Nullable Site site) {
        String message = String.format("'%s' set the context class loader of '%s', a thread that was already running tasks%s: it was "
                        + "%s, and is %s. %d task%s began there with it since. Each looks up its services and resources there without "
                        + "having asked for it, one that was running when it changed saw both, and the thread keeps that loader's "
                        + "classes alive. Give the loader to the tasks that need it instead, or set it in the ThreadFactory.",
                leak.setBy, seen.thread, leak.place.isEmpty() ? "" : ", at " + leak.place, seen.before, leak.after,
                times, times == 1 ? "" : "s");
        r.violations.add(message);
        r.structuredViolations.add(new Violation("ThreadContextClassLoaderLeak", IssueSeverity.HIGH, message,
                site == null ? List.of() : List.of(site),
                Map.of("setBy", leak.setBy, "before", seen.before, "after", leak.after, "times", times,
                        "thread", seen.thread, "location", leak.place),
                Instant.now()));
    }

    /** What {@link #analyze()} found. */
    public static final class Report {
        /** Findings as human-readable lines, for the text report. */
        public final List<String> violations = new ArrayList<>();
        /** The same findings as {@link Violation} objects, for machine-readable reports. */
        public final List<Violation> structuredViolations = new ArrayList<>();

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            return !violations.isEmpty();
        }

        @Override
        public String toString() {
            return ReportSections.findingsText("CONTEXT CLASS LOADER LEFT ON A THREAD", violations, REMEDY);
        }
    }
}
