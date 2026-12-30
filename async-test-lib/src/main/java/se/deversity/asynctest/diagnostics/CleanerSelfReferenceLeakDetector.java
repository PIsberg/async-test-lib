package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Reports a {@link java.lang.ref.Cleaner} action that holds the very object it is to clean up after (#2324).
 *
 * <p>A {@code Cleaner} runs an action once the object registered with it can no longer be reached, and it keeps
 * the action until then. An action that holds the object keeps it reachable: it is never collected, the action
 * never runs, and the memory, file or handle it was to free stays taken. A lambda that uses a field of
 * {@code this}, a method reference such as {@code this::free}, and an inner class all hold {@code this}.
 *
 * <p>At the registration the fields of the action are followed to the object, at most {@value #MAX_LINKS} deep:
 * <ul>
 *   <li>a path of {@code final} fields, which is what a lambda captures and an inner class keeps, holds for as
 *       long as the action does, and is reported;</li>
 *   <li>a field of the action itself that is not {@code final} may be cleared later, so the path is looked for
 *       again when the run is analyzed, and reported if it is still there;</li>
 *   <li>any other field that can change, an array, and the inside of a class of the JDK are not followed. So a
 *       {@code WeakReference} to the object is silent, and so is a list it is an element of.</li>
 * </ul>
 *
 * <p>With the agent every woven {@code Cleaner.register} is looked at. Without it, in an
 * {@code @AsyncTest(includes = DetectorType.CLEANER_SELF_REFERENCE_LEAK)}:
 * <pre>{@code
 * var detector = AsyncTestContext.cleanerSelfReferenceLeakDetector();
 * Runnable action = () -> free(handle);
 * detector.recordRegistration(window, action);
 * CLEANER.register(window, action);
 * }</pre>
 *
 * @since 1.18.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER, note = "Findings are a ConcurrentHashMap, bounded by MAX_KEPT, from what was found to a count and the last registration. That one holds its action strongly, as the Cleaner does, and the registered object only weakly: a reference to it would be the very leak this reports.")
@AITestDriven(testLocation = "src/test/java/se/deversity/asynctest/diagnostics/CleanerSelfReferenceLeakDetectorTest.java", framework = {AITestDriven.Framework.JUNIT_5}, coverageGoal = 80)
public final class CleanerSelfReferenceLeakDetector {

    private static final String REMEDY = "let the action hold only what it has to free: a static nested class or a "
            + "record with the handle, or a lambda made in a static method, and no lambda, method reference or inner "
            + "class that uses this. If it needs the object for something else, a WeakReference to it.";

    /** The longest path followed, in fields. */
    static final int MAX_LINKS = 4;

    /** At most this many objects are looked at for one registration. */
    private static final int MAX_OBJECTS = 64;

    /** At most this many distinct findings are kept. */
    private static final int MAX_KEPT = 256;

    /** The fields of a class that may hold an object and can be read, its own and those it inherits. */
    private static final ClassValue<List<Field>> REFERENCES = new ClassValue<>() {
        @Override
        protected List<Field> computeValue(Class<?> type) {
            return referencesOf(type);
        }
    };

    /** An object on the way, and the field of the one before that holds it. */
    private record Step(Object object, @Nullable Step from, String field, int links, boolean fixed) {
    }

    /**
     * One finding: an action that holds the object it was registered for.
     *
     * @param fixed whether every field on the path is {@code final}
     */
    record Held(String object, String action, String path, String place, boolean fixed) {
    }

    /** The last registration a finding was seen at. */
    private record Registration(Runnable action, WeakReference<Object> object, SiteCapture.@Nullable Site site) {
    }

    /** How often one was seen, and where last. */
    private static final class Seen {
        final LongAdder times = new LongAdder();
        volatile @Nullable Registration last;
    }

    private final Map<Held, Seen> found = new ConcurrentHashMap<>();

    /**
     * Records that {@code action} is registered with a {@code Cleaner} for {@code registered}. Its fields are
     * looked at now; it is not run.
     *
     * @param registered the object whose collection is to start the action; {@code null} is ignored
     * @param action     the action itself, not one that wraps it; {@code null} is ignored
     */
    public void recordRegistration(@Nullable Object registered, @Nullable Runnable action) {
        if (registered == null || action == null) {
            return;
        }
        Step end = pathTo(registered, action);
        if (end == null) {
            return;
        }
        SiteCapture.Site site = SiteCapture.capture().orElse(null);
        Held held = new Held(registered.getClass().getName().substring(registered.getClass().getName().lastIndexOf('.') + 1),
                FunctionNames.of(action), textOf(end), site == null ? "" : site.render(), end.fixed);
        Seen seen = found.get(held);
        if (seen == null) {
            if (found.size() >= MAX_KEPT) {
                return;
            }
            seen = found.computeIfAbsent(held, first -> new Seen());
        }
        seen.times.increment();
        seen.last = new Registration(action, new WeakReference<>(registered), site);
    }

    /** {@return the end of the shortest path from {@code action} to {@code registered}, or {@code null}} */
    @SuppressWarnings("ReferenceEquality") // the very object
    private static @Nullable Step pathTo(Object registered, Object action) {
        Queue<Step> open = new ArrayDeque<>();
        Set<Object> met = Collections.newSetFromMap(new IdentityHashMap<>());
        open.add(new Step(action, null, "", 0, true));
        met.add(action);
        for (Step at = open.poll(); at != null; at = open.poll()) {
            if (at.object == registered) { // NOPMD CompareObjectsWithEquals - identity
                return at;
            }
            if (at.links == MAX_LINKS) {
                continue;
            }
            for (Field field : REFERENCES.get(at.object.getClass())) {
                boolean fixed = Modifier.isFinal(field.getModifiers());
                Object held = fixed || at.links == 0 ? read(field, at.object) : null;
                if (held != null && met.size() < MAX_OBJECTS && met.add(held)) {
                    open.add(new Step(held, at, field.getName(), at.links + 1, at.fixed && fixed));
                }
            }
        }
        return null;
    }

    private static @Nullable Object read(Field field, Object owner) {
        try {
            return field.get(owner);
        } catch (IllegalAccessException closed) {
            return null; // it was open when its class was first looked at
        }
    }

    private static List<Field> referencesOf(Class<?> type) {
        List<Field> fields = new ArrayList<>();
        for (Class<?> at = type; at != null && !ofTheJdk(at); at = at.getSuperclass()) {
            for (Field field : declaredBy(at)) {
                if (!Modifier.isStatic(field.getModifiers()) && !field.getType().isPrimitive() && field.trySetAccessible()) {
                    fields.add(field);
                }
            }
        }
        return List.copyOf(fields);
    }

    private static Field[] declaredBy(Class<?> type) {
        try {
            return type.getDeclaredFields();
        } catch (LinkageError missing) {
            return new Field[0]; // the class of a field is not on the class path
        }
    }

    /**
     * {@return whether {@code type} is the JDK's own, whose fields are not looked at} An array counts as one. The agent
     * opens some packages of the JDK to this library, and what is found may not depend on which.
     */
    private static boolean ofTheJdk(Class<?> type) {
        ClassLoader loader = type.getClassLoader();
        return type.isArray() || loader == null || loader.equals(ClassLoader.getPlatformClassLoader());
    }

    /** {@return the path in code, such as {@code action.this$0.owner}} */
    private static String textOf(Step end) {
        StringBuilder text = new StringBuilder();
        for (Step at = end; at != null; at = at.from) {
            text.insert(0, at.from == null ? "action" : "." + at.field);
        }
        return text.toString();
    }

    /** {@return whether the path is there now} One through a field that can change may be gone. */
    private static boolean stillHeld(Registration last) {
        Object object = last.object.get();
        return object != null && pathTo(object, last.action) != null;
    }

    /**
     * Judges the registrations recorded during the run.
     *
     * @return the actions that hold the object they were registered for
     */
    public Report analyze() {
        Report r = new Report();
        found.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.comparing(Held::toString)))
                .forEach(entry -> add(r, entry.getKey(), entry.getValue()));
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    private static void add(Report r, Held held, Seen seen) {
        Registration last = seen.last;
        if (last == null || (!held.fixed && !stillHeld(last))) {
            return;
        }
        long times = seen.times.sum();
        String message = String.format("The cleaning action (%s) of a %s holds that object itself, as %s (registered %d "
                        + "time%s%s). The Cleaner keeps the action, so the object is never collected, the action never "
                        + "runs unless clean() is called, and what it was to free leaks.",
                held.action, held.object, held.path, times, times == 1 ? "" : "s",
                held.place.isEmpty() ? "" : ", at " + held.place);
        r.violations.add(message);
        r.structuredViolations.add(new Violation("CleanerSelfReferenceLeak", IssueSeverity.HIGH, message,
                last.site == null ? List.of() : List.of(last.site),
                Map.of("object", held.object, "action", held.action, "path", held.path, "times", times,
                        "location", held.place),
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
            return ReportSections.findingsText("CLEANER ACTION HOLDS ITS OWN OBJECT", violations, REMEDY);
        }
    }
}
