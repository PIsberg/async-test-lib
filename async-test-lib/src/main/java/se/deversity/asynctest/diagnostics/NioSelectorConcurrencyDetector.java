package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.nio.channels.ClosedSelectorException;
import java.nio.channels.Selector;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Detects a {@link Selector}'s key set used off its event loop, channels registered off the loop
 * with no wakeup, and selectors left open at the end of a round (#2166).
 *
 * <p>A {@code Selector} is safe to share, but its key sets are not: iterating
 * {@code selectedKeys()} on one thread while another selects throws
 * {@code ConcurrentModificationException} or corrupts the set (measured on JDK 21 and 27: 795 and
 * 294 exceptions in 1.5 s of off-loop iteration). A channel registered, or an interest set changed,
 * from another thread while the loop is inside {@code select()} does not block on JDK 11 and
 * later, but the selection in progress does not see it: the loop sleeps until its timeout or an
 * unrelated event (measured: 2.8 s of a 3 s timeout), unless the registering thread calls
 * {@code wakeup()} after it. The usual fix is the reactor pattern: other threads queue the work
 * and call {@code wakeup()}, and the loop thread registers and drains the keys.
 *
 * <p>Call {@link #recordSelect(Selector)} before a {@code select} or {@code selectNow},
 * {@link #recordKeySetAccess(Selector)} before using {@code selectedKeys()} or {@code keys()},
 * {@link #recordRegister(Selector)} or {@link #recordInterestOpsChange(Selector)} after one,
 * {@link #recordWakeup(Selector)} at a {@code wakeup()}, and {@link #recordOpened(Selector)} after
 * {@code Selector.open()}. Each round is judged when the next starts, and the last at
 * {@link #analyze()}:
 * <ul>
 *   <li>{@code keySetRace} ({@code HIGH}): one thread used a selector's key set while another
 *       selected on it or used it too, and the two held no JVM lock in common. A selection
 *       counts as holding the selector and its selected-key set, which is what it synchronizes
 *       on, so key-set use inside {@code synchronized (selector.selectedKeys())} is silent;</li>
 *   <li>{@code registerWithoutWakeup} ({@code HIGH}): a thread that never selected on the
 *       selector registered a channel or changed an interest set while another thread selected
 *       on it in the same round, and did not call {@code wakeup()} afterwards;</li>
 *   <li>{@code unclosedSelector} ({@code MEDIUM}): a selector opened in the round is still open
 *       when the round is judged.</li>
 * </ul>
 *
 * <p>Both concurrency rules are judged on what happened in the round, not on whether the threads
 * met, so they hold on a run where nothing collided. A JVM lock counts only when it is on the
 * thread's {@link HeldLocks} set and confirmed held. At most {@value #MAX_EVENTS_PER_ROUND} events
 * are kept per round.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.NIO_SELECTOR_CONCURRENCY)}:
 * <pre>{@code
 * var d = AsyncTestContext.nioSelectorConcurrencyDetector();
 * d.recordSelect(selector);
 * selector.select();
 * d.recordKeySetAccess(selector);
 * selector.selectedKeys().forEach(this::handle);
 * }</pre>
 *
 * @since 1.16.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER,
    note = "Events of the current round go on a ConcurrentLinkedQueue bounded by an AtomicInteger, "
        + "which keeps each thread's own events in program order. A round is judged on the runner "
        + "thread in markInvocationStart, after its workers finished, or on a copy in analyze(); "
        + "findings are tallies in a ConcurrentHashMap, each under its own monitor.")
@AITestDriven(
    framework = {AITestDriven.Framework.JUNIT_5},
    coverageGoal = 80,
    testLocation = "src/test/java/se/deversity/asynctest/diagnostics/NioSelectorConcurrencyDetectorTest.java"
)
public final class NioSelectorConcurrencyDetector implements RoundScoped {

    /** Events kept per round; past it they are counted and dropped. */
    static final int MAX_EVENTS_PER_ROUND = 8192;

    private static final String REMEDY = "Keep a selector's key sets on its event-loop thread. "
            + "Other threads queue registrations and interest changes for the loop and call "
            + "selector.wakeup() after queuing; a register() made off the loop must be followed by "
            + "wakeup(). Close every selector you open, in a finally.";

    private static final String KEY_SET_RACE = "keySetRace";
    private static final String NO_WAKEUP = "registerWithoutWakeup";
    private static final String UNCLOSED = "unclosedSelector";

    enum Kind { OPEN, SELECT, KEYS, REGISTER, WAKEUP }

    /** One recorded call on a selector. */
    static final class Event {
        final Kind kind;
        final Selector selector;
        final long threadId;
        final String thread;
        final List<Object> jvmLocks;
        final String what;

        Event(Kind kind, Selector selector, String what, List<Object> jvmLocks) {
            Thread t = Thread.currentThread();
            this.kind = kind;
            this.selector = selector;
            this.threadId = t.threadId();
            this.thread = t.getName();
            this.jvmLocks = jvmLocks;
            this.what = what;
        }

        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // locks are themselves by identity
        boolean sharesAJvmLockWith(Event other) {
            for (Object mine : jvmLocks) {
                for (Object theirs : other.jvmLocks) {
                    if (mine == theirs) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    /** Findings of one kind for one selector; guarded by its own monitor. */
    static final class Tally {
        final String issue;
        final String selector;
        long count;
        @Nullable String last;

        Tally(String issue, String selector) {
            this.issue = issue;
            this.selector = selector;
        }
    }

    private final Queue<Event> round = new ConcurrentLinkedQueue<>();
    private final AtomicInteger roundSize = new AtomicInteger();
    private final LongAdder dropped = new LongAdder();
    private final Map<String, Tally> judged = new ConcurrentHashMap<>();
    private final UnnamedLabels labels = new UnnamedLabels();

    /**
     * Records that {@code selector} was opened by the calling thread.
     *
     * @param selector the selector; {@code null} records nothing
     */
    public void recordOpened(@Nullable Selector selector) {
        add(Kind.OPEN, selector, "open", false);
    }

    /**
     * Records that the calling thread is about to select on {@code selector}.
     *
     * @param selector the selector; {@code null} records nothing
     */
    public void recordSelect(@Nullable Selector selector) {
        add(Kind.SELECT, selector, "select", true);
    }

    /**
     * Records that the calling thread is about to use {@code selectedKeys()} or {@code keys()}.
     *
     * @param selector the selector; {@code null} records nothing
     */
    public void recordKeySetAccess(@Nullable Selector selector) {
        add(Kind.KEYS, selector, "key set", true);
    }

    /**
     * Records that the calling thread registered a channel with {@code selector}.
     *
     * @param selector the selector; {@code null} records nothing
     */
    public void recordRegister(@Nullable Selector selector) {
        add(Kind.REGISTER, selector, "register", false);
    }

    /**
     * Records that the calling thread changed the interest set of a key of {@code selector}.
     *
     * @param selector the selector; {@code null} records nothing
     */
    public void recordInterestOpsChange(@Nullable Selector selector) {
        add(Kind.REGISTER, selector, "interestOps", false);
    }

    /**
     * Records that the calling thread called {@code wakeup()} on {@code selector}.
     *
     * @param selector the selector; {@code null} records nothing
     */
    public void recordWakeup(@Nullable Selector selector) {
        add(Kind.WAKEUP, selector, "wakeup", false);
    }

    private void add(Kind kind, @Nullable Selector selector, String what, boolean withLocks) {
        if (selector == null) {
            return;
        }
        if (roundSize.incrementAndGet() > MAX_EVENTS_PER_ROUND) {
            roundSize.decrementAndGet();
            dropped.increment();
            return;
        }
        List<Object> locks = withLocks && HeldLocks.depth() > 0
                ? NioFileLockConcurrencyDetector.jvmLocksHeld() : List.of();
        if (kind == Kind.SELECT) {
            locks = new ArrayList<>(locks);
            locks.add(selector);                       // a selection synchronizes on the selector
            try {
                locks.add(selector.selectedKeys());   // and then on its selected-key set
            } catch (ClosedSelectorException ignored) {
                // a closed selector has no key set to hold; the selection itself will throw
            }
        }
        round.add(new Event(kind, selector, what, locks));
    }

    /** Judges the round that just ended and starts a new one. */
    @Override
    public void markInvocationStart() {
        List<Event> ended = new ArrayList<>(round);
        round.clear();
        roundSize.set(0);
        judge(ended, judged);
    }

    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // selectors are grouped by identity
    private void judge(List<Event> events, Map<String, Tally> into) {
        List<List<Event>> bySelector = new ArrayList<>();
        for (Event e : events) {
            List<Event> group = null;
            for (List<Event> g : bySelector) {
                if (g.get(0).selector == e.selector) {
                    group = g;
                    break;
                }
            }
            if (group == null) {
                group = new ArrayList<>();
                bySelector.add(group);
            }
            group.add(e);
        }
        for (List<Event> onSelector : bySelector) {
            judgeOne(onSelector, into);
        }
    }

    private void judgeOne(List<Event> events, Map<String, Tally> into) {
        Selector selector = events.get(0).selector;
        String label = labels.of(selector, "selector");
        for (int i = 0; i < events.size(); i++) {
            Event a = events.get(i);
            if (a.kind != Kind.KEYS) {
                continue;
            }
            for (int j = 0; j < events.size(); j++) {
                Event b = events.get(j);
                boolean usesKeys = b.kind == Kind.SELECT || (b.kind == Kind.KEYS && j > i);
                if (usesKeys && b.threadId != a.threadId && !a.sharesAJvmLockWith(b)) {
                    tally(into, KEY_SET_RACE, label, String.format(
                            "thread '%s' used the key set while thread '%s' ran %s, holding no lock in common",
                            a.thread, b.thread, b.what));
                }
            }
        }
        for (int i = 0; i < events.size(); i++) {
            Event reg = events.get(i);
            if (reg.kind != Kind.REGISTER || selectedOn(events, reg.threadId)) {
                continue;
            }
            Event loop = otherSelector(events, reg.threadId);
            if (loop != null && !wokeAfter(events, i)) {
                tally(into, NO_WAKEUP, label, String.format(
                        "thread '%s' ran %s off the loop thread '%s' and never called wakeup() after it",
                        reg.thread, reg.what, loop.thread));
            }
        }
        for (Event e : events) {
            if (e.kind == Kind.OPEN && selector.isOpen()) {
                tally(into, UNCLOSED, label, String.format(
                        "thread '%s' opened it and it was still open when the round ended", e.thread));
                break;
            }
        }
    }

    private static boolean selectedOn(List<Event> events, long threadId) {
        for (Event e : events) {
            if (e.kind == Kind.SELECT && e.threadId == threadId) {
                return true;
            }
        }
        return false;
    }

    private static @Nullable Event otherSelector(List<Event> events, long threadId) {
        for (Event e : events) {
            if (e.kind == Kind.SELECT && e.threadId != threadId) {
                return e;
            }
        }
        return null;
    }

    private static boolean wokeAfter(List<Event> events, int index) {
        long threadId = events.get(index).threadId;
        for (int k = index + 1; k < events.size(); k++) {
            Event e = events.get(k);
            if (e.kind == Kind.WAKEUP && e.threadId == threadId) {
                return true;
            }
        }
        return false;
    }

    private static void tally(Map<String, Tally> into, String issue, String label, String last) {
        Tally t = into.computeIfAbsent(issue + '|' + label, k -> new Tally(issue, label));
        synchronized (t) {
            t.count++;
            t.last = last;
        }
    }

    /** {@return events dropped because a round passed {@value #MAX_EVENTS_PER_ROUND}} */
    public long droppedEvents() {
        return dropped.sum();
    }

    /**
     * Analyses what has been recorded, the current round included, and builds the report.
     *
     * @return the findings this detector collected during the run
     */
    public Report analyze() {
        Map<String, Tally> all = new LinkedHashMap<>();
        for (Map.Entry<String, Tally> e : judged.entrySet()) {
            Tally src = e.getValue();
            Tally copy = new Tally(src.issue, src.selector);
            synchronized (src) {
                copy.count = src.count;
                copy.last = src.last;
            }
            all.put(e.getKey(), copy);
        }
        judge(new ArrayList<>(round), all);
        Report r = new Report();
        for (Tally t : all.values()) {
            if (t.count == 0 || t.last == null) {
                continue;
            }
            String what;
            IssueSeverity severity = IssueSeverity.HIGH;
            if (KEY_SET_RACE.equals(t.issue)) {
                what = "Selector key set used off its loop on %s: the key sets are not thread-safe, so "
                        + "a concurrent selection throws ConcurrentModificationException or corrupts them";
            } else if (NO_WAKEUP.equals(t.issue)) {
                what = "Registration without wakeup on %s: a selection already in progress does not see "
                        + "it, so the loop sleeps until its timeout or an unrelated event";
            } else {
                what = "Unclosed selector %s: it holds an OS polling descriptor and a wakeup pipe";
                severity = IssueSeverity.MEDIUM;
            }
            String msg = String.format(what, t.selector) + String.format(" (%d time(s), last: %s).", t.count, t.last);
            Map<String, Object> attributes = new LinkedHashMap<>();
            attributes.put("issue", t.issue);
            attributes.put("selector", t.selector);
            attributes.put("count", (int) Math.min(Integer.MAX_VALUE, t.count));
            attributes.put("last", t.last);
            r.violations.add(msg);
            r.structuredViolations.add(new Violation("NioSelectorConcurrency", severity, msg, List.of(),
                    Map.copyOf(attributes), Instant.now()));
        }
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    /** Clears every event and finding. */
    public void reset() {
        round.clear();
        roundSize.set(0);
        judged.clear();
        dropped.reset();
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
            if (violations.isEmpty()) {
                return "NIO SELECTOR CONCURRENCY - clean";
            }
            StringBuilder sb = new StringBuilder("NIO SELECTOR CONCURRENCY DETECTED:\n");
            for (String v : violations) {
                sb.append("  - ").append(v).append('\n');
            }
            sb.append("  Fix: ").append(REMEDY).append('\n');
            return sb.toString();
        }
    }
}
