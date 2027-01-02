package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Detects iteration over {@link Collections#synchronizedList},
 * {@link Collections#synchronizedMap}, or {@link Collections#synchronizedSet} wrappers
 * without holding the wrapper's intrinsic lock.
 *
 * <p>The Javadoc for these wrappers explicitly requires:
 * <pre>{@code
 * synchronized (list) {
 *     Iterator i = list.iterator();
 *     while (i.hasNext()) foo(i.next());
 * }
 * }</pre>
 * Iterating without synchronization allows another thread to modify the collection
 * mid-iteration, causing {@link ConcurrentModificationException} or silently skipped elements.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.SYNCHRONIZED_COLLECTION_ITERATION)}:
 * <pre>{@code
 * var mon = AsyncTestContext.synchronizedCollectionIterationDetector();
 * List<String> list = Collections.synchronizedList(new ArrayList<>());
 * mon.recordWrapperCreated(list, "my-list");
 * // later — holdingLock = false means not inside synchronized(list) { }
 * mon.recordIterationStarted(list, Thread.currentThread(), false);
 * }</pre>
 */
public class SynchronizedCollectionIterationDetector extends AbstractInstanceDetector<SynchronizedCollectionIterationDetector.WrapperInfo> implements RoundScoped {

    static final class WrapperInfo {
        final String name;
        final AtomicInteger unsafeIterations = new AtomicInteger();
        final List<String>  details          = new CopyOnWriteArrayList<>();
        /** Per thread, the element it last saw absent and the locks it held then (#1159). */
        final Map<Long, AbsentCheck> absentChecks = new ConcurrentHashMap<>();
        /** Per element, the threads of this round that saw it absent and then added it. */
        final Map<ElementKey, Set<Long>> roundAdders = new ConcurrentHashMap<>();
        /** Per element, the locks every such pair of this round held throughout. */
        final Map<ElementKey, int[]> roundPairLocks = new ConcurrentHashMap<>();
        /** The round that last left something in the three above; see {@link #roundInProgress()} (#1658). */
        volatile int usedIn;
        final AtomicInteger checkThenAdds = new AtomicInteger();
        /** Every thread the run saw use this object: iterate it, check it, add to it, or call it (#1608). */
        final Set<Long> threads = ConcurrentHashMap.newKeySet();
        /**
         * Whether a test declared the wrapper with {@link #recordWrapperCreated}: the test then
         * asserts it is shared, and its unguarded iterations are reported whoever was seen (#1608).
         */
        volatile boolean declared;
        /** The state of the object whose monitor guards this one's iteration, when that is another object. */
        volatile @Nullable WrapperInfo monitorState;

        WrapperInfo(String name) { this.name = name; }

        /**
         * {@return whether a thread other than one that iterated could have changed it} Some thread
         * other than the first used this object or the object whose monitor guards it. An unguarded
         * iteration of a wrapper one thread made and used alone, a private copy of a
         * {@code Properties}, has no one to race with (#1608).
         */
        boolean usedByMoreThanOneThread() {
            WrapperInfo monitor = monitorState;
            if (threads.size() > 1 || (monitor != null && monitor.threads.size() > 1)) {
                return true;
            }
            if (monitor == null || monitor.threads.isEmpty() || threads.isEmpty()) {
                return false;
            }
            return !threads.containsAll(monitor.threads);
        }
    }

    /** What a thread saw when {@code contains} said an element was absent. */
    // A carrier, never compared or hashed.
    @SuppressWarnings("ArrayRecordComponent")
    record AbsentCheck(ElementKey element, int[] locks) {
    }

    /**
     * An element by the list's own idea of sameness, {@code equals}, so two elements whose hashes
     * collide stay two. Both calls run the caller's code inside their test, and a hook must never
     * throw from its recording path, so an element whose {@code equals} throws matches nothing.
     */
    record ElementKey(@Nullable Object element, int hash) {

        /** {@return the key for {@code element}, or {@code null} when its {@code hashCode} throws} */
        static @Nullable ElementKey of(@Nullable Object element) {
            try {
                return new ElementKey(element, Objects.hashCode(element));
            } catch (RuntimeException unhashable) {
                return null;
            }
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof ElementKey key) || key.hash != hash) {
                return false;
            }
            try {
                return Objects.equals(element, key.element);
            } catch (RuntimeException incomparable) {
                return false;
            }
        }
    }

    @Override
    WrapperInfo newState(Object instance, String label) {
        return new WrapperInfo(label);
    }

    /**
     * Register a synchronized wrapper created by {@code Collections.synchronized*(collection)}.
     *
     * @param wrapper the wrapper object being recorded, tracked by identity
     * @param name a label identifying the wrapper in the report
     */
    public void recordWrapperCreated(Object wrapper, String name) {
        if (wrapper == null) return;
        // computeIfAbsent, not put: an @AsyncTest body runs once per worker, so this is called
        // again for a wrapper already being tracked. Installing fresh state there discarded
        // every unsafe iteration counted so far. The first label wins, which is the right way
        // round - a name is cosmetic and the observations are the finding.
        stateFor(wrapper, name, "collection").declared = true;
    }

    /**
     * Record an iteration starting on a synchronized wrapper.
     *
     * @param wrapper     the synchronized wrapper collection
     * @param thread      the iterating thread
     * @param holdingLock {@code true} if the caller is inside {@code synchronized(wrapper) { }}
     */
    public void recordIterationStarted(Object wrapper, Thread thread, boolean holdingLock) {
        if (wrapper == null || thread == null) return;
        WrapperInfo info = trackedState(wrapper);
        if (info == null) return;
        SelfGuard.addThreadId(info.threads, thread.threadId());
        if (holdingLock) return;
        // Counted every time, described the first few: an iteration in a loop would otherwise grow
        // the copy-on-write list, and copy it, once per pass on the threads being watched.
        if (info.unsafeIterations.incrementAndGet() > MAX_DETAILS) return;
        info.details.add(String.format(
            "Thread '%s' iterated '%s' without holding synchronized(%s) — "
            + "concurrent modification may cause ConcurrentModificationException or skipped elements",
            thread.getName(), info.name, info.name));
    }

    /** How many unsafe iterations of one wrapper are described; the rest are counted. */
    static final int MAX_DETAILS = 10;

    /** Map views the agent saw handed out, to the map whose monitor guards them. */
    private final Map<IdentityKey, Object> viewOwners = new ConcurrentHashMap<>();

    /**
     * Records that {@code view} is a {@code keySet}, {@code values} or {@code entrySet} view of
     * the synchronized map {@code owner}, which the agent saw returned by a woven call. Such a view
     * iterates under the map's monitor, not its own.
     *
     * @param view  the view the map returned
     * @param owner the synchronized map
     * @since 1.13.2
     */
    public void recordView(Object view, Object owner) {
        if (view == null || owner == null) return;
        viewOwners.putIfAbsent(new IdentityKey(view), owner);
    }

    /**
     * Records an iteration the agent saw start: a woven {@code iterator()} or {@code stream()} on a
     * {@code Collections.synchronized*} wrapper. The wrapper is judged against the monitor it
     * really synchronizes on: a map view the agent saw handed out against its map; otherwise the
     * wrapper's private {@code mutex}, which the agent's {@code java.util} opening lets the library
     * read (#996), so a set or a view the run did not see being made is judged against its real
     * lock too. Without that opening a synchronized list is judged against itself, and a
     * synchronized set or collection is not judged, because it may be a map's view and judging it
     * against its own monitor would report the documented {@code synchronized (map)} idiom. The views
     * of a {@code Properties} are of the same classes and need no lock, so they are not judged.
     *
     * @param collection the wrapper being iterated
     * @param thread     the iterating thread
     * @since 1.13.2
     */
    @SuppressWarnings("ReferenceEquality") // the monitor is the wrapper itself, or another object
    public void agentIteration(Object collection, Thread thread) {
        if (collection == null || thread == null) return;
        Object owner = viewOwners.get(IdentityKey.lookup(collection));
        Object mutex = SynchronizedMutexes.mutexOf(collection);
        Object monitor;
        String label;
        if (owner != null) {
            // The owner can itself be a part of a map, a subMap or headMap, which locks the whole one (#2380).
            monitor = mutex != null ? mutex : owner;
            label = owner.getClass().getSimpleName() + " view";
        } else if (mutex != null) {
            // The wrapper's own lock, read with java.util opened by the agent (#996): itself for a
            // plain wrapper, the map for a view, the parent list for a subList.
            monitor = mutex;
            label = collection.getClass().getSimpleName();
        } else {
            String type = collection.getClass().getName();
            if (!"java.util.Collections$SynchronizedList".equals(type)
                    && !"java.util.Collections$SynchronizedRandomAccessList".equals(type)) {
                return;
            }
            monitor = collection;
            label = "SynchronizedList";
        }
        if (monitor instanceof Properties) {
            return; // its views are weakly consistent, and its javadoc asks for no lock (#2379)
        }
        WrapperInfo state = seeded(stateFor(collection, null, label), collection);
        if (monitor != collection && state.monitorState == null) { // NOPMD CompareObjectsWithEquals - another object, not an unequal one
            state.monitorState = seeded(stateFor(monitor, null, monitor.getClass().getSimpleName()), monitor);
        }
        recordIterationStarted(collection, thread, Thread.holdsLock(monitor));
    }

    /**
     * Records a {@code contains} on a synchronized list the agent saw (#1159). Each call is safe and
     * the pair with the {@code add} after it is not. A check that found the element ends the
     * pattern, and one that did not waits for this thread's next add.
     *
     * @param list    the synchronized list
     * @param element what was looked for
     * @param found   what {@code contains} returned
     * @since 1.14.1
     */
    public void agentContains(Object list, @Nullable Object element, boolean found) {
        if (list == null) return;
        WrapperInfo state = seeded(stateFor(list, null, "SynchronizedList"), list);
        long thread = Thread.currentThread().threadId();
        SelfGuard.addThreadId(state.threads, thread);
        ElementKey key = found ? null : ElementKey.of(element);
        if (key == null) {
            state.absentChecks.remove(thread);
        } else {
            state.absentChecks.put(thread, new AbsentCheck(key, HeldLocks.intersect(null, list, true)));
            used(state);
        }
    }

    /**
     * Records an {@code add} on a synchronized list the agent saw (#1159). Two threads of a round
     * that each saw one element absent and then added it, with no lock held across both pairs, have
     * each acted on an answer the other made stale, and the list now holds it twice. An add with no
     * check before it, or of another element, is an ordinary add.
     *
     * @param list    the synchronized list
     * @param element what is being added
     * @since 1.14.1
     */
    public void agentAdd(Object list, @Nullable Object element) {
        if (list == null) return;
        WrapperInfo state = trackedState(list);
        if (state == null) return;
        long thread = Thread.currentThread().threadId();
        SelfGuard.addThreadId(state.threads, thread);
        AbsentCheck check = state.absentChecks.remove(thread);
        if (check == null) return;
        ElementKey key = ElementKey.of(element);
        if (key == null || !key.equals(check.element())) return;
        int[] held = HeldLocks.intersect(check.locks(), list, true);
        int[] common = state.roundPairLocks.merge(key, held, Lockset::intersect);
        Set<Long> adders = state.roundAdders.computeIfAbsent(key, ignored -> ConcurrentHashMap.newKeySet());
        adders.add(thread);
        used(state);
        if (adders.size() >= 2 && common.length == 0) {
            state.checkThenAdds.incrementAndGet();
        }
    }

    /**
     * Records a woven call on a {@code Collections.synchronized*} wrapper or a {@code Hashtable}
     * this detector already tracks, as a wrapper or as the monitor a wrapper's iteration needs
     * (#1608). Only which threads used it is kept: an iteration without the lock is reported only
     * when some other thread was seen using the wrapper or its monitor. A thread that used it only
     * before the first iteration of it is not seen, which can hide a race in a one-round run,
     * never invent one.
     *
     * @param receiver the wrapper or map the call was made on
     * @since 1.15.0
     */
    public void agentTouched(Object receiver) {
        if (receiver == null) return;
        long thread = Thread.currentThread().threadId();
        WrapperInfo state = trackedState(receiver);
        if (state != null) {
            SelfGuard.addThreadId(state.threads, thread);
        } else {
            noteEarlyUser(receiver, thread);
        }
    }

    /** A slot of {@link #earlyUsers} no thread has filled. */
    private static final long NO_THREAD = Long.MIN_VALUE;

    /** How many untracked wrappers and maps {@link #earlyUsers} remembers at most. */
    private static final int MAX_EARLY_USERS = 4096;

    /**
     * The first two threads that used a wrapper or map this detector does not track yet, by
     * identity and held weakly (#1632). A wrapper is tracked from its first iteration, check or
     * add; a writer that used it only before then was not counted, so a one-round run in which
     * another thread filled a map and this one then walked its view without the lock read as one
     * thread and stayed silent. Bounded, and emptied as the objects are collected.
     */
    private final Map<Object, long[]> earlyUsers = new ConcurrentHashMap<>();

    /** Where the weak keys of {@link #earlyUsers} arrive once their objects are collected. */
    private final java.lang.ref.ReferenceQueue<Object> earlyUsersGone = new java.lang.ref.ReferenceQueue<>();

    private void noteEarlyUser(Object receiver, long thread) {
        for (java.lang.ref.Reference<?> gone = earlyUsersGone.poll(); gone != null; gone = earlyUsersGone.poll()) {
            earlyUsers.remove(gone);
        }
        long[] users = earlyUsers.get(IdentityKey.lookup(receiver));
        if (users == null) {
            if (earlyUsers.size() >= MAX_EARLY_USERS) {
                return;
            }
            users = earlyUsers.computeIfAbsent(new IdentityKey.Weak(receiver, earlyUsersGone),
                    ignored -> new long[] {thread, NO_THREAD});
        }
        synchronized (users) {
            if (users[0] != thread && users[1] == NO_THREAD) {
                users[1] = thread;
            }
        }
    }

    /** {@return {@code state}, with the threads that used its object before it was tracked} */
    private WrapperInfo seeded(WrapperInfo state, Object instance) {
        long[] users = earlyUsers.remove(IdentityKey.lookup(instance));
        if (users != null) {
            synchronized (users) {
                for (long thread : users) {
                    if (thread != NO_THREAD) {
                        SelfGuard.addThreadId(state.threads, thread);
                    }
                }
            }
        }
        return state;
    }

    /**
     * Closes the round in progress: the runner orders rounds, so a check in one says nothing about
     * an add in the next.
     *
     * @since 1.14.1
     */
    @Override
    public void markInvocationStart() {
        closeRound(state -> {
            state.absentChecks.clear();
            state.roundAdders.clear();
            state.roundPairLocks.clear();
        });
    }

    /** Has the next round start clear {@code state}; called once the use is in its maps. */
    private void used(WrapperInfo state) {
        int round = roundInProgress();
        if (state.usedIn != round) {
            state.usedIn = round;
            usedThisRound(state);
        }
    }

    /**
     * {@return report of unsafe iterations}
     */
    public SynchronizedCollectionIterationReport analyze() {
        SynchronizedCollectionIterationReport r = new SynchronizedCollectionIterationReport();
        for (WrapperInfo w : states()) {
            if (w.unsafeIterations.get() > 0 && (w.declared || w.usedByMoreThanOneThread())) {
                r.violations.add(String.format("'%s': %d unsafe iteration(s) detected",
                    w.name, w.unsafeIterations.get()));
                r.details.addAll(w.details);
            }
            if (w.checkThenAdds.get() > 0) {
                r.violations.add(String.format("'%s': %d check-then-add(s): two threads each saw one "
                    + "element absent and added it, with no lock held across the check and the add",
                    w.name, w.checkThenAdds.get()));
            }
        }
        if (r.hasIssues()) {
            // Stated here, never read back from the text, which holds names and messages of the test (#2259).
            IssueSeverity severity = IssueSeverity.HIGH;
            for (String finding : r.violations) {
                r.structuredViolations.add(new Violation("SynchronizedCollectionIteration", severity,
                        finding, List.of(), Map.of(), Instant.now()));
            }
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    /** Report produced by {@link #analyze()}. */
    public static class SynchronizedCollectionIterationReport {
        final List<String> violations = new ArrayList<>();
        /** The findings as Violations, at the severity this detector states. */
        public final List<Violation> structuredViolations = new ArrayList<>();
        final List<String> details    = new ArrayList<>();

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() { return !violations.isEmpty(); }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder("SYNCHRONIZED COLLECTION ITERATION WITHOUT LOCK:\n");
            for (String v : violations) sb.append("  - ").append(v).append("\n");
            for (String d : details)    sb.append("    * ").append(d).append("\n");
            sb.append("  Fix: wrap iteration in synchronized(collection) { ... }, "
                    + "or switch to ConcurrentHashMap / CopyOnWriteArrayList");
            return sb.toString();
        }
    }
}
