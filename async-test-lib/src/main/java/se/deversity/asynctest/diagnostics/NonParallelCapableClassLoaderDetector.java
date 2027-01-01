package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reports a class loader of the program that several threads load classes with, and that never called
 * {@link ClassLoader#registerAsParallelCapable()} (#2329).
 *
 * <p>The JVM and {@link ClassLoader#loadClass(String)} lock while they load a class: one lock for each class name in a
 * loader that is registered, and the loader itself in one that is not. So its loads wait for each other, and if two
 * such loaders ask each other for classes, one thread holds the first and waits for the second while another does the
 * reverse. That is the deadlock the registration was added to the JDK for.
 *
 * <p>A loader that calls {@code registerAsParallelCapable()} is still not registered when a superclass between it and
 * the JDK's did not: the call then returns {@code false}, which few look at. {@code URLClassLoader} is registered, and a
 * subclass of it is not until it says so. So the loader itself is asked.
 *
 * <p>Findings:
 * <ul>
 *   <li>HIGH: loaders that were seen calling into each other, each with its own lock held. The threads need only meet;</li>
 *   <li>MEDIUM: one that two or more threads loaded with.</li>
 * </ul>
 *
 * <p>With the agent every woven {@code loadClass(String)} and {@code Class.forName(String, boolean, ClassLoader)} is
 * watched. Without it, in an
 * {@code @AsyncTest(includes = DetectorType.NON_PARALLEL_CAPABLE_CLASSLOADER)}:
 * <pre>{@code
 * var detector = AsyncTestContext.nonParallelCapableClassLoaderDetector();
 * detector.enterLoad(loader);
 * try {
 *     loader.loadClass(name);
 * } finally {
 *     detector.exitLoad();
 * }
 * }</pre>
 *
 * @since 1.17.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER, note = "What is kept for a loader is in concurrent maps keyed by identity, and the loads a thread is inside of are in a ThreadLocal. No lock is taken while a load runs: the caller may hold the lock of a loader, and one of the detector's own would join the order this looks for.")
@AITestDriven(testLocation = "src/test/java/se/deversity/asynctest/diagnostics/NonParallelCapableClassLoaderDetectorTest.java", framework = {AITestDriven.Framework.JUNIT_5}, coverageGoal = 80)
public final class NonParallelCapableClassLoaderDetector {

    private static final String REMEDY = "add static { ClassLoader.registerAsParallelCapable(); } to the loader and to each "
            + "of your superclasses of it, or the call returns false; then lock getClassLoadingLock(name) and not the "
            + "loader where it overrides loadClass.";

    /** At most this many loaders are followed. */
    private static final int MAX_KEPT = 4_096;

    /** What is known of one loader that is not registered. */
    private static final class Used {
        final Set<Long> threads = ConcurrentHashMap.newKeySet();
        /** The loaders it called into with its own lock held. */
        final Map<ClassLoader, Call> into = new IdentityMap<>();
        volatile SiteCapture.@Nullable Site site;
    }

    /**
     * One loader calling into another with its own lock held.
     *
     * @param site where
     * @param held the other locks the thread held each time: with one of them held on the way back too, no two threads
     *             can be on their ways at once
     */
    private record Call(SiteCapture.Site site, List<Object> held) {

        /** {@return this, for a thread that holds {@code now}} */
        Call alsoWith(List<Object> now) {
            return held.isEmpty() ? this : new Call(site, common(held, now));
        }

        @SuppressWarnings("ReferenceEquality") // a lock is itself by identity
        static List<Object> common(List<Object> some, List<Object> others) {
            return some.stream().filter(lock -> others.stream().anyMatch(other -> other == lock)).toList(); // NOPMD CompareObjectsWithEquals - identity
        }
    }

    private final Map<ClassLoader, Used> loaders = new IdentityMap<>();
    private final ThreadLocal<Deque<ClassLoader>> loading = ThreadLocal.withInitial(ArrayDeque::new);

    /**
     * Records that the calling thread is about to load a class with {@code loader}. Pair it with {@link #exitLoad()} in
     * a {@code finally}.
     *
     * @param loader the one asked first, which may delegate to others
     */
    public void enterLoad(ClassLoader loader) {
        Deque<ClassLoader> outer = loading.get();
        if (isJudged(loader)) {
            Used used = used(loader);
            if (used != null) {
                if (used.threads.add(Thread.currentThread().threadId())) {
                    used.site = SiteCapture.capture().orElse(null);
                }
                if (!Thread.holdsLock(loader)) { // a thread that has the lock waits for nobody
                    for (ClassLoader caller : outer) { // a lambda's caller, in the JDK, would be the place of the call
                        calledInto(caller, loader, outer);
                    }
                }
            }
        }
        outer.push(loader);
    }

    /** Records that the load {@link #enterLoad} announced last on this thread ended. */
    public void exitLoad() {
        loading.get().poll();
    }

    private void calledInto(ClassLoader caller, ClassLoader loader, Deque<ClassLoader> outer) {
        Used used = loaders.get(caller);
        if (used == null || !Thread.holdsLock(caller)) {
            return; // it is registered, or locks nothing
        }
        List<Object> held = heldBeside(caller, outer);
        Call known = used.into.get(loader);
        if (known == null) {
            Call first = SiteCapture.capture().map(site -> new Call(site, held)).orElse(null);
            known = first == null ? null : used.into.putIfAbsent(loader, first);
        }
        if (known != null) { // two at once may lose one's answer, which leaves a lock too many and so a finding fewer
            used.into.compute(loader, (key, call) -> call == null ? null : call.alsoWith(held));
        }
    }

    /** {@return the locks the calling thread holds other than {@code caller}: loaders it is inside of, and those the agent saw} */
    @SuppressWarnings("ReferenceEquality") // a lock is itself by identity
    private static List<Object> heldBeside(ClassLoader caller, Deque<ClassLoader> outer) {
        List<Object> held = new ArrayList<>();
        for (ClassLoader other : outer) {
            if (other != caller && Thread.holdsLock(other)) { // NOPMD CompareObjectsWithEquals - identity
                held.add(other);
            }
        }
        for (int i = 0, depth = HeldLocks.depth(); i < depth; i++) {
            Object lock = HeldLocks.heldFromTop(i);
            if (lock != null && lock != caller // NOPMD CompareObjectsWithEquals - identity
                    && AlienCallUnderLockDetector.heldByCurrentThread(lock)) {
                held.add(lock);
            }
        }
        return held;
    }

    private @Nullable Used used(ClassLoader loader) {
        Used used = loaders.get(loader);
        if (used == null && loaders.size() < MAX_KEPT) {
            used = loaders.computeIfAbsent(loader, first -> new Used());
        }
        return used;
    }

    /** {@return whether {@code loader} is of the program and locks itself} */
    private static boolean isJudged(ClassLoader loader) {
        ClassLoader definedBy = loader.getClass().getClassLoader();
        return !loader.isRegisteredAsParallelCapable() && definedBy != null
                && !definedBy.equals(ClassLoader.getPlatformClassLoader());
    }

    /**
     * Judges the loads recorded during the run.
     *
     * @return the loaders that call into each other with their locks held, and the ones threads share
     */
    public Report analyze() {
        Map<String, Violation> crossed = new TreeMap<>();
        Map<String, Violation> shared = new TreeMap<>();
        Set<ClassLoader> inACycle = IdentityMap.newKeySet();
        loaders.forEach((loader, used) -> used.into.forEach((other, there) -> {
            Used usedThere = loaders.get(other);
            Call back = usedThere == null ? null : usedThere.into.get(loader);
            if (back != null && Call.common(there.held, back.held).isEmpty()) {
                inACycle.add(loader);
                inACycle.add(other);
                addCrossed(crossed, loader, other, there.site, back.site);
            }
        }));
        loaders.forEach((loader, used) -> {
            if (used.threads.size() > 1 && !inACycle.contains(loader)) {
                addShared(shared, loader, used);
            }
        });
        Report r = new Report();
        List.of(crossed, shared).forEach(some -> some.values().forEach(v -> {
            r.violations.add(v.message());
            r.structuredViolations.add(v);
        }));
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    private static void addCrossed(Map<String, Violation> to, ClassLoader one, ClassLoader other, SiteCapture.Site there,
                                   SiteCapture.Site back) {
        String first = nameOf(one);
        String second = nameOf(other);
        boolean inOrder = first.compareTo(second) <= 0;
        String names = inOrder ? first + " and " + second : second + " and " + first;
        List<SiteCapture.Site> sites = inOrder ? List.of(there, back) : List.of(back, there);
        String message = String.format("the class loaders %s call into each other, at %s and at %s, each with its own lock held. "
                        + "Neither is registered as parallel capable, so that lock is the loader itself, and two threads that "
                        + "come from different sides wait for each other for good.",
                names, sites.get(0).render(), sites.get(1).render());
        to.putIfAbsent(names, new Violation("NonParallelCapableClassLoader", IssueSeverity.HIGH, message, sites,
                Map.of("issue", "crossedLoaders", "loader", names), Instant.now()));
    }

    private static void addShared(Map<String, Violation> to, ClassLoader loader, Used used) {
        SiteCapture.Site site = used.site;
        String name = nameOf(loader);
        String message = String.format("%d threads loaded classes with a %s, at %s, which is not registered as parallel capable. "
                        + "Each load locks the whole loader and not the one class name, so they wait for each other, and it "
                        + "can deadlock with another such loader that it delegates to.",
                used.threads.size(), name, site == null ? "an unknown place" : site.render());
        to.putIfAbsent(name, new Violation("NonParallelCapableClassLoader", IssueSeverity.MEDIUM, message,
                site == null ? List.of() : List.of(site),
                Map.of("issue", "sharedLoader", "loader", name, "threads", used.threads.size()), Instant.now()));
    }

    /** {@return the same for every loader of a class and name, so each round's is one finding} */
    private static String nameOf(ClassLoader loader) {
        String type = loader.getClass().getSimpleName();
        String kind = type.isEmpty() ? loader.getClass().getName() : type;
        return loader.getName() == null ? kind : kind + " \"" + loader.getName() + "\"";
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
            return ReportSections.findingsText("CLASS LOADER THAT LOCKS ITSELF", violations, REMEDY);
        }
    }
}
