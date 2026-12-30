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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Reports a live view of a collection that one thread reads while another changes the collection
 * behind it (#2323).
 *
 * <p>{@code Collections.unmodifiableList(list)}, {@code list.subList(...)} and {@code map.keySet()} are no
 * copies. "Unmodifiable" says that the holder of the view cannot change it, not that nobody does: each
 * change to the collection shows through, with nothing ordering it against the reader. The reader finds
 * a half-made change, or its iterator throws {@code ConcurrentModificationException}.
 *
 * <p>{@code SHARED_COLLECTIONS} tells collections apart by identity, so it sees a view that is only read
 * and a list only one thread uses. This detector resolves the view to its collection first and reports
 * two uses of it when
 * <ul>
 *   <li>they are by two threads, in one round, and at least one changes the collection;</li>
 *   <li>they went through different objects, at least one of them a view: two uses of one object are
 *       {@code SHARED_COLLECTIONS}' to judge;</li>
 *   <li>no lock is common to both, and nothing the library sees orders one after the other.</li>
 * </ul>
 *
 * <p>A copy ({@code List.copyOf}), a view of a {@code ConcurrentHashMap} or a
 * {@code CopyOnWriteArrayList}, and a collection nobody changes after the view was handed out are silent.
 *
 * <p>Usage, without the agent:
 * <pre>{@code
 * @AsyncTest(includes = DetectorType.UNMODIFIABLE_VIEW_BACKING_MUTATION)
 * void catalogIsListedWhileItGrows() {
 *     var detector = AsyncTestContext.unmodifiableViewBackingMutationDetector();
 *     detector.recordBackingWrite(items);
 *     items.add("tea");
 *     detector.recordViewRead(view, items);
 *     view.forEach(this::print);
 * }
 * }</pre>
 *
 * @since 1.18.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER, note = "Per-collection state in the weakly keyed ConcurrentHashMap of AbstractInstanceDetector. The uses of a round are an immutable list behind an AtomicReference: a use is published by compare-and-set first and compared with the others after, so of two concurrent uses at least one sees the other. Locks are kept as identity hashes, as SelfGuard keeps them, because the collection itself may be one and would keep its own state alive.")
@AITestDriven(testLocation = "src/test/java/se/deversity/asynctest/diagnostics/UnmodifiableViewBackingMutationDetectorTest.java", framework = {AITestDriven.Framework.JUNIT_5}, coverageGoal = 80)
public final class UnmodifiableViewBackingMutationDetector
        extends AbstractInstanceDetector<UnmodifiableViewBackingMutationDetector.BackingState> implements RoundScoped {

    private static final String REMEDY = "hand out a copy where a snapshot was meant (List.copyOf, Set.copyOf, "
            + "Map.copyOf), taken by the thread that changes the collection. Where the readers should see changes, "
            + "use a CopyOnWriteArrayList or a ConcurrentHashMap behind the view, or hold one lock for each change "
            + "and for each read, iteration included.";

    /** At most this many uses of one collection are kept in a round. */
    private static final int MAX_USES = 64;

    /** One use of the collection: by whom, through which object, and what guarded it. */
    static final class Use {
        final long thread;
        final String threadName;
        final boolean write;
        final int via;
        final @Nullable Class<?> view;
        final String operation;
        final HappensBefore.@Nullable Stamp stamp;
        final int[] locks;

        Use(Thread by, boolean write, int via, @Nullable Class<?> view, String operation,
                HappensBefore.@Nullable Stamp stamp, int[] locks) {
            this.thread = by.threadId();
            this.threadName = by.getName();
            this.write = write;
            this.via = via;
            this.view = view;
            this.operation = operation;
            this.stamp = stamp;
            this.locks = locks;
        }

        private boolean isOf(long by, boolean writing, int through) {
            return thread == by && write == writing && via == through;
        }

        private boolean racesWith(Use other) {
            return thread != other.thread && (write || other.write) && via != other.via
                    && (view != null || other.view != null)
                    && !HappensBefore.ordered(other.thread, other.stamp, thread, stamp)
                    && !HappensBefore.ordered(thread, stamp, other.thread, other.stamp)
                    && !shareALock(locks, other.locks);
        }

        private static boolean shareALock(int[] mine, int[] theirs) {
            for (int one : mine) {
                for (int other : theirs) {
                    if (one == other) {
                        return true;
                    }
                }
            }
            return false;
        }

        private String describe() {
            return String.format("%s%s on thread '%s'", operation,
                    view == null ? "" : " through " + LiveViews.nameOf(view), threadName);
        }
    }

    /** The uses of one round, replaced as a whole. */
    record Uses(int round, List<Use> all) { }

    /** Two uses nothing keeps apart. */
    record Race(Use first, Use second) { }

    /** What is known of one collection. */
    static final class BackingState {
        final String label;
        final String type;
        final AtomicReference<@Nullable Uses> uses = new AtomicReference<>();
        final AtomicReference<@Nullable Race> race = new AtomicReference<>();
        final AccessSites sites = new AccessSites();

        BackingState(String label, String type) {
            this.label = label;
            this.type = type;
        }
    }

    /** One finding over every collection it was seen on. */
    private static final class Tally {
        int collections;
        @Nullable BackingState shown;
        @Nullable Race race;
    }

    private final AtomicInteger round = new AtomicInteger();

    @Override
    BackingState newState(Object instance, String label) {
        return new BackingState(label, instance.getClass().getSimpleName());
    }

    @Override
    boolean keepsAfterCollection(BackingState state) {
        return state.race.get() != null;
    }

    /** Starts a new round: uses of different rounds are not compared. */
    @Override
    public void markInvocationStart() {
        round.incrementAndGet();
    }

    /**
     * Takes a woven call on a collection or map, which may be a view of another.
     *
     * @param used      the receiver
     * @param operation the method called, for the report
     * @param write     whether the call changes the receiver
     */
    @API(status = Status.INTERNAL)
    public void agentAccess(Object used, String operation, boolean write) {
        if (write && LiveViews.refusesWrites(used)) {
            return; // it throws
        }
        Object backing = LiveViews.backingOf(used);
        if (!LiveViews.mayGuardItself(backing)) {
            use(backing, used, operation, write);
        }
    }

    /**
     * Records that the calling thread reads {@code backing} through {@code view}.
     *
     * @param view    the view, such as what {@code Collections.unmodifiableList} returned; {@code null}
     *                is ignored
     * @param backing the collection or map behind it; {@code null} is ignored
     */
    public void recordViewRead(@Nullable Object view, @Nullable Object backing) {
        if (view != null && backing != null) {
            use(LiveViews.backingOf(backing), view, "a read", false);
        }
    }

    /**
     * Records that the calling thread changes {@code backing} directly.
     *
     * @param backing the collection or map; {@code null} is ignored
     */
    public void recordBackingWrite(@Nullable Object backing) {
        if (backing != null) {
            use(LiveViews.backingOf(backing), backing, "a write", true);
        }
    }

    @SuppressWarnings("ReferenceEquality") // the very collection, and the very stamp
    private void use(Object backing, Object used, String operation, boolean write) {
        BackingState state = stateFor(backing, null);
        if (state.race.get() != null) {
            state.sites.note(write, operation);
            return;
        }
        Thread me = Thread.currentThread();
        int via = System.identityHashCode(used);
        HappensBefore.Stamp now = HappensBefore.current();
        int[] locks = HeldLocks.intersect(null, backing, write);
        if (locks.length == 0) {
            Use before = known(state, me.threadId(), write, via);
            if (before != null && before.locks.length == 0 && before.stamp == now) { // NOPMD CompareObjectsWithEquals - identity
                return; // nothing new to compare: a use that came since was compared with that one
            }
        }
        Use mine = new Use(me, write, via, used == backing ? null : used.getClass(), // NOPMD CompareObjectsWithEquals - identity
                operation, now, locks);
        for (Use other : published(state, mine)) {
            if (mine.racesWith(other) && state.race.compareAndSet(null, new Race(other, mine))) {
                state.sites.note(write, operation);
                return;
            }
        }
    }

    /** {@return the last use of this round by one thread, of one kind, through one object; {@code null} for none} */
    private @Nullable Use known(BackingState state, long thread, boolean write, int via) {
        Uses uses = state.uses.get();
        if (uses != null && uses.round() == round.get()) {
            for (Use use : uses.all()) {
                if (use.isOf(thread, write, via)) {
                    return use;
                }
            }
        }
        return null;
    }

    /** {@return the uses of this round with {@code mine} among them, in place of the last one like it} */
    private List<Use> published(BackingState state, Use mine) {
        int now = round.get();
        while (true) {
            Uses before = state.uses.get();
            List<Use> after = before == null || before.round() != now ? new ArrayList<>() : new ArrayList<>(before.all());
            after.removeIf(use -> use.isOf(mine.thread, mine.write, mine.via));
            if (after.size() >= MAX_USES) {
                after.remove(0);
            }
            after.add(mine);
            if (state.uses.compareAndSet(before, new Uses(now, after))) {
                return after;
            }
        }
    }

    /**
     * Judges the uses recorded during the run. A collection made anew for each round is one finding.
     *
     * @return the views read, or changed, while another thread used the collection behind them
     */
    public Report analyze() {
        Report r = new Report();
        Map<String, Tally> found = new HashMap<>();
        for (BackingState state : states()) {
            Race race = state.race.get();
            if (race != null) {
                Tally tally = found.computeIfAbsent(kindOf(state, race), kind -> new Tally());
                tally.collections++;
                if (tally.shown == null || state.sites.sites().size() > tally.shown.sites.sites().size()) {
                    tally.shown = state;
                    tally.race = race;
                }
            }
        }
        found.entrySet().stream().sorted(Map.Entry.comparingByKey(Comparator.naturalOrder()))
                .forEach(entry -> add(r, entry.getValue()));
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    /** {@return what makes two races one finding: the type, and what was done through what, in either order} */
    private static String kindOf(BackingState state, Race race) {
        String one = halfOf(race.first());
        String other = halfOf(race.second());
        return state.type + '|' + (one.compareTo(other) < 0 ? one + '|' + other : other + '|' + one);
    }

    private static String halfOf(Use use) {
        return use.operation + '|' + (use.view == null ? "" : LiveViews.nameOf(use.view));
    }

    private static void add(Report r, Tally tally) {
        BackingState state = tally.shown;
        Race race = tally.race;
        if (state == null || race == null) {
            return; // each tally was made for one
        }
        Use write = race.first().write ? race.first() : race.second();
        Use other = race.first().write ? race.second() : race.first();
        Class<?> view = other.view != null ? other.view : write.view;
        String viewName = view == null ? "a view" : LiveViews.nameOf(view);
        String of = tally.collections == 1 ? state.label : tally.collections + " of type " + state.type;
        String message = String.format("%s: %s and %s, under no common lock and in no order. %s is a live view and "
                        + "no copy, so a reader finds changes half made, and an iterator throws.",
                of, write.describe(), other.describe(), viewName);
        r.violations.add(message);
        r.sites.add(state.sites);
        r.structuredViolations.add(new Violation("UnmodifiableViewBackingMutation", IssueSeverity.HIGH, message,
                state.sites.sites(), Map.of("view", viewName, "collection", of, "type", state.type,
                        "collections", tally.collections, "write", write.describe(), "other", other.describe()),
                Instant.now()));
    }

    /** What {@link #analyze()} found. */
    public static final class Report {
        /** Findings as human-readable lines, for the text report. */
        public final List<String> violations = new ArrayList<>();
        /** The same findings as {@link Violation} objects, for machine-readable reports. */
        public final List<Violation> structuredViolations = new ArrayList<>();
        private final List<AccessSites> sites = new ArrayList<>();

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            return !violations.isEmpty();
        }

        @Override
        public String toString() {
            if (violations.isEmpty()) {
                return "No live view was read while its collection changed.";
            }
            StringBuilder sb = new StringBuilder("LIVE VIEW READ WHILE ITS COLLECTION CHANGES:\n");
            for (int i = 0; i < violations.size(); i++) {
                sites.get(i).print(sb, "  ", violations.get(i));
            }
            return sb.append("  Fix: ").append(REMEDY).toString();
        }
    }
}
