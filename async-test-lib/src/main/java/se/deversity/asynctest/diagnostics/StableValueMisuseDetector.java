package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

/**
 * Detects misuse of Java 25+ {@code StableValue} (JEP 502 — Stable Values,
 * Preview in JDK 25, continuing in JDK 26).
 *
 * <p>{@code StableValue<T>} is a <em>deferred-immutable</em> holder: it is
 * unset at construction and may be set <strong>at most once</strong>. Once set,
 * its content is treated by the JVM as a true constant (it can be constant-folded
 * like a {@code final} field), while still allowing the assignment to happen
 * lazily. This makes it the modern, thread-safe replacement for the
 * double-checked-locking and holder-class lazy-initialization idioms.
 *
 * <p>The safety guarantees only hold if the access pattern respects the
 * at-most-once contract. This detector flags the patterns that break it:
 *
 * <p><strong>Issues detected:</strong>
 * <ul>
 *   <li><b>Read before set</b> — {@code orElseThrow()} / {@code get()} invoked
 *       before any value has been set; this throws {@code NoSuchElementException}
 *       at runtime. Under concurrency this is a publication race: a reader can
 *       observe the holder before the writer's {@code trySet} completes.</li>
 *   <li><b>Double set</b> — a second {@code setOrThrow(...)} (or a {@code trySet}
 *       with a conflicting value) after the holder is already set. {@code setOrThrow}
 *       throws {@code IllegalStateException}; {@code trySet} silently drops the
 *       second value — a lost update when callers assume their write won.</li>
 *   <li><b>Reentrant computation</b> — the supplier passed to {@code orElseSet(...)}
 *       reads the <em>same</em> {@code StableValue} (directly or transitively) while
 *       it is still computing. This is a self-deadlock / {@code IllegalStateException}
 *       on the JDK implementation and an infinite recursion in hand-rolled holders.</li>
 *   <li><b>Set contention</b> — many distinct threads race to set the same holder.
 *       Correct but wasteful: all-but-one supplier invocation is discarded, so a
 *       costly supplier is computed N times for one stored result (design smell).</li>
 * </ul>
 *
 * <p><strong>Usage:</strong>
 * <pre>{@code
 * private static final StableValue<Config> CONFIG = StableValue.of();
 *
 * @AsyncTest(threads = 16, includes = DetectorType.STABLE_VALUE_MISUSE)
 * void testLazyConfig() {
 *     var detector = AsyncTestContext.stableValueMisuseDetector();
 *     String name = "CONFIG";
 *
 *     detector.recordSupplierStart(name, Thread.currentThread());
 *     Config c = CONFIG.orElseSet(() -> loadConfig()); // at-most-once
 *     detector.recordSupplierEnd(name, Thread.currentThread());
 *
 *     detector.recordRead(name, Thread.currentThread());
 *     use(c);
 * }
 * }</pre>
 *
 * <p><strong>Naming the holder.</strong> Each record method has an overload that also takes the
 * {@code StableValue} itself, and that one is the more precise: a name only labels a holder, so
 * two holders under one name are judged as one and one holder under two names as two. Keyed by
 * the name, a holder's state lasts one round, since a name reused by a fresh holder each round
 * would otherwise read as set once per round, and so a static holder set in each of two rounds is
 * missed. Keyed by the holder, its state lasts the run: that second set is reported, while a
 * holder built per round is a new holder, and set contention is still judged per round. Use one
 * form or the other for any one holder; the two are tracked apart.
 *
 * @since 1.7.0
 */
public class StableValueMisuseDetector implements RoundScoped {

    /** Above this many distinct threads racing one holder, we warn about wasted supplier work. */
    private static final int SET_CONTENTION_THRESHOLD = 3;

    private static final class State {
        final AtomicBoolean set = new AtomicBoolean(false);
        final Set<Long> settingThreadIds = ConcurrentHashMap.newKeySet();
        final AtomicBoolean contentionReported = new AtomicBoolean(false);
    }

    /**
     * Per-holder state, keyed by the caller-supplied name for the current round, or by the
     * holder's {@link IdentityKey} for the whole run when the caller names the holder.
     */
    private final Map<Object, State> states = new ConcurrentHashMap<>();

    /**
     * Names set in any round so far. A read in a later round of a name set earlier is not a
     * read before set: the holder may be a static one that round set, and the name alone cannot
     * say it is not.
     */
    private final Set<Object> setInAnEarlierRound = ConcurrentHashMap.newKeySet();

    /** Names or holders already warned about for contention, so the warning is made once each. */
    private final Set<Object> contentionWarned = ConcurrentHashMap.newKeySet();

    // Per-thread set of holder keys (names or IdentityKeys) whose orElseSet supplier is running.
    private final Map<Long, Set<Object>> activeSuppliers = new ConcurrentHashMap<>();

    private final List<String> readBeforeSetReports  = Collections.synchronizedList(new ArrayList<>());
    private final List<String> doubleSetReports       = Collections.synchronizedList(new ArrayList<>());
    private final List<String> reentrantReports       = Collections.synchronizedList(new ArrayList<>());
    private final List<String> contentionWarnings     = Collections.synchronizedList(new ArrayList<>());

    private final AtomicInteger totalReads = new AtomicInteger(0);
    private final AtomicInteger totalSets  = new AtomicInteger(0);

    private State stateFor(Object key) {
        State s = states.get(key);
        if (s == null) {
            s = states.computeIfAbsent(key, k -> new State());
        }
        return s;
    }

    private static String labelOf(IdentityKey key, @Nullable String name) {
        return name != null ? name : key.toString();
    }

    /**
     * Closes the previous invocation round: clears the per-thread in-flight state it left
     * over, and the per-holder state a name reused in the next round would otherwise carry.
     *
     * <p>Called by {@code ConcurrencyRunner} before each round, after the previous round's
     * workers have all finished, so nothing is legitimately in flight when it runs.
     *
     * <p>The record methods are paired, and a {@code recordSupplierStart} whose matching
     * {@code recordSupplierEnd} never runs - because the caller's supplier threw and the caller had no
     * {@code finally} - leaves an entry behind. Platform worker threads are pooled, so the same
     * thread comes back for the next round and that stale entry made the next round's first
     * computation look like a reentrant supplier. Clearing here bounds the damage to the round that
     * produced it (#498).
     *
     * @since 1.11.2
     */
    @Override
    public void markInvocationStart() {
        activeSuppliers.clear();
        // The holder state is per object, and a name is all the detector has. A test that
        // builds its StableValue per round (an instance field, a fixture) reuses the name for a
        // new, unset holder, and carrying the old state over read its one set as a second one
        // and its setters from every round as threads racing it. So a double set and set
        // contention are judged within a round; only "was it ever set" survives. A holder the
        // caller named is the same holder next round, so its state stays, less its setters.
        states.entrySet().removeIf(e -> {
            if (e.getKey() instanceof IdentityKey) {
                e.getValue().settingThreadIds.clear();
                return false;
            }
            if (e.getValue().set.get()) {
                setInAnEarlierRound.add(e.getKey());
            }
            return true;
        });
    }

    /**
     * Record a value-set attempt ({@code trySet} / {@code setOrThrow}) on the holder.
     * A second attempt after the holder is already set is reported as a double-set.
     *
     * @param name   a descriptive name for the StableValue (e.g. field name)
     * @param thread the current thread
     */
    public void recordSet(String name, Thread thread) {
        if (name == null || thread == null) return;
        noteSet(name, name, thread);
    }

    /**
     * Record a value-set attempt ({@code trySet} / {@code setOrThrow}) on {@code holder}. A
     * second attempt on the same holder, in any round and under any name, is a double-set.
     *
     * @param holder the {@code StableValue} being set, which identifies it;
     *               {@code null} records by {@code name} alone, as
     *               {@link #recordSet(String, Thread)} does
     * @param name   the label the report prints for the holder, or {@code null} to print its
     *               class and identity hash
     * @param thread the current thread
     * @since 1.12.3
     */
    @API(status = Status.EXPERIMENTAL)
    public void recordSet(@Nullable Object holder, @Nullable String name, Thread thread) {
        if (holder == null) {
            if (name != null) recordSet(name, thread);
        } else if (thread != null) {
            IdentityKey key = IdentityKey.lookup(holder);
            noteSet(key, labelOf(key, name), thread);
        }
    }

    private void noteSet(Object key, String name, Thread thread) {
        totalSets.incrementAndGet();
        State s = stateFor(key);
        s.settingThreadIds.add(thread.threadId());

        boolean wasAlreadySet = !s.set.compareAndSet(false, true);
        if (wasAlreadySet) {
            doubleSetReports.add(
                "Thread " + thread.getName() + " (id=" + thread.threadId() + "): "
                + "StableValue '" + name + "' set again after it was already set. "
                + "setOrThrow() throws IllegalStateException here; trySet() silently drops "
                + "this value — a lost update if this writer assumed it won."
            );
        }

        // Record once per holder, the first time the distinct-thread count crosses
        // the threshold. The one-shot flag avoids both duplicates and the missed-edge
        // race of comparing size() to an exact value under concurrent adds.
        if (s.settingThreadIds.size() >= SET_CONTENTION_THRESHOLD
                && s.contentionReported.compareAndSet(false, true)
                && contentionWarned.add(key)) {
            contentionWarnings.add(
                "StableValue '" + name + "': " + s.settingThreadIds.size()
                + " distinct threads raced to set it. Only one value is stored; the "
                + "supplier work of the losers is discarded. Prefer a single orElseSet(...) "
                + "with an idempotent, side-effect-free supplier."
            );
        }
    }

    /**
     * Record a read ({@code orElseThrow()} / {@code get()}) on the holder.
     * A read before any set is reported as a read-before-set (NoSuchElementException risk).
     *
     * @param name   a descriptive name for the StableValue
     * @param thread the current thread
     */
    public void recordRead(String name, Thread thread) {
        if (name == null || thread == null) return;
        noteRead(name, name, thread);
    }

    /**
     * Record a read ({@code orElseThrow()} / {@code get()}) on {@code holder}. A read before that
     * holder was set, in this round or an earlier one, is a read-before-set; another holder set
     * under the same name does not excuse it.
     *
     * @param holder the {@code StableValue} being read, which identifies it;
     *               {@code null} records by {@code name} alone, as
     *               {@link #recordRead(String, Thread)} does
     * @param name   the label the report prints for the holder, or {@code null} to print its
     *               class and identity hash
     * @param thread the current thread
     * @since 1.12.3
     */
    @API(status = Status.EXPERIMENTAL)
    public void recordRead(@Nullable Object holder, @Nullable String name, Thread thread) {
        if (holder == null) {
            if (name != null) recordRead(name, thread);
        } else if (thread != null) {
            IdentityKey key = IdentityKey.lookup(holder);
            noteRead(key, labelOf(key, name), thread);
        }
    }

    private void noteRead(Object key, String name, Thread thread) {
        totalReads.incrementAndGet();
        State s = stateFor(key);
        if (!s.set.get() && !setInAnEarlierRound.contains(key)) {
            readBeforeSetReports.add(
                "Thread " + thread.getName() + " (id=" + thread.threadId() + "): "
                + "StableValue '" + name + "' read via orElseThrow()/get() before it was set — "
                + "this throws NoSuchElementException. Use orElseSet(supplier) for lazy init, "
                + "or guard the read after confirming the value is present."
            );
        }
    }

    /**
     * Record the start of an {@code orElseSet(supplier)} computation. If the same
     * holder's supplier is already running on this thread, the supplier is reading
     * the value it is meant to produce (reentrant computation).
     *
     * <p>Pair this with {@code recordSupplierEnd} in a {@code finally}. A supplier or mapping
     * function that throws past an unpaired start leaves the entry in flight, and every later
     * record on this thread then reads as re-entrancy. {@link #markInvocationStart()} bounds
     * that to the round it happened in; only a {@code finally} prevents it inside one.
     *
     * @param name   a descriptive name for the StableValue
     * @param thread the current thread
     */
    public void recordSupplierStart(String name, Thread thread) {
        if (name == null || thread == null) return;
        noteSupplierStart(name, name, thread);
    }

    /**
     * Record the start of {@code holder}'s {@code orElseSet(supplier)} computation. It is
     * reentrant when that holder's supplier is already running on this thread, under any name;
     * another holder's supplier under the same name is not. Pair it with
     * {@link #recordSupplierEnd(Object, String, Thread)} in a {@code finally}, for the reason
     * {@link #recordSupplierStart(String, Thread)} gives.
     *
     * @param holder the {@code StableValue} whose supplier starts, which identifies it;
     *               {@code null} records by {@code name} alone, as
     *               {@link #recordSupplierStart(String, Thread)} does
     * @param name   the label the report prints for the holder, or {@code null} to print its
     *               class and identity hash
     * @param thread the current thread
     * @since 1.12.3
     */
    @API(status = Status.EXPERIMENTAL)
    public void recordSupplierStart(@Nullable Object holder, @Nullable String name, Thread thread) {
        if (holder == null) {
            if (name != null) recordSupplierStart(name, thread);
        } else if (thread != null) {
            IdentityKey key = IdentityKey.lookup(holder);
            noteSupplierStart(key, labelOf(key, name), thread);
        }
    }

    private void noteSupplierStart(Object key, String name, Thread thread) {
        long tid = thread.threadId();
        Set<Object> running = activeSuppliers.computeIfAbsent(tid, k -> ConcurrentHashMap.newKeySet());
        if (!running.add(key)) {
            reentrantReports.add(
                "Thread " + thread.getName() + " (id=" + tid + "): "
                + "StableValue '" + name + "' orElseSet() supplier re-entered the same holder "
                + "while it was still computing. The JDK throws IllegalStateException to break "
                + "the cycle; a hand-rolled holder would recurse infinitely. Remove the "
                + "self-reference from the supplier."
            );
        }
    }

    /**
     * Record the successful completion of an {@code orElseSet(supplier)} computation.
     * Marks the holder as set.
     *
     * @param name   a descriptive name for the StableValue
     * @param thread the current thread
     */
    public void recordSupplierEnd(String name, Thread thread) {
        if (name == null || thread == null) return;
        noteSupplierEnd(name, thread);
    }

    /**
     * Record the successful completion of {@code holder}'s {@code orElseSet(supplier)}
     * computation. Marks that holder as set for the rest of the run.
     *
     * @param holder the {@code StableValue} whose supplier completed, which identifies it;
     *               {@code null} records by {@code name} alone, as
     *               {@link #recordSupplierEnd(String, Thread)} does
     * @param name   not used once {@code holder} is given, since a completed supplier reports
     *               nothing; it keeps the four overloads alike
     * @param thread the current thread
     * @since 1.12.3
     */
    @API(status = Status.EXPERIMENTAL)
    public void recordSupplierEnd(@Nullable Object holder, @Nullable String name, Thread thread) {
        if (holder == null) {
            if (name != null) recordSupplierEnd(name, thread);
        } else if (thread != null) {
            noteSupplierEnd(IdentityKey.lookup(holder), thread);
        }
    }

    private void noteSupplierEnd(Object key, Thread thread) {
        long tid = thread.threadId();
        Set<Object> running = activeSuppliers.get(tid);
        if (running != null) {
            running.remove(key);
        }
        State s = stateFor(key);
        s.settingThreadIds.add(tid);
        s.set.set(true);
    }

    /**
     * Analyze all recorded StableValue events for misuse patterns.
     *
     * @return a report describing detected issues
     */
    public StableValueMisuseReport analyze() {
        StableValueMisuseReport report801 = new StableValueMisuseReport(
            new ArrayList<>(readBeforeSetReports),
            new ArrayList<>(doubleSetReports),
            new ArrayList<>(reentrantReports),
            new ArrayList<>(contentionWarnings),
            totalReads.get(),
            totalSets.get()
        );
        report801.fillStructuredViolations();
        return DetectorFailurePolicy.checkedReport(this, report801);
    }

    /**
     * Report of StableValue misuse analysis.
     */
    public static class StableValueMisuseReport {
        private final List<String> readBeforeSetIssues;
        private final List<String> doubleSetIssues;
        private final List<String> reentrantIssues;
        /** The findings as Violations, at the severity this detector states. */
        public final List<Violation> structuredViolations = new ArrayList<>();

        /** Adds a Violation per finding (#801); called once by the detector before it returns the report. */
        void fillStructuredViolations() {
            if (!hasIssues()) {
                return;
            }
            // Stated here, never read back from the text, which holds names and messages of the test (#2259).
            IssueSeverity severity = severity();
                for (String finding : readBeforeSetIssues) {
                    structuredViolations.add(new Violation("StableValueMisuse", severity,
                            finding, List.of(), Map.of(), Instant.now()));
                }
                for (String finding : doubleSetIssues) {
                    structuredViolations.add(new Violation("StableValueMisuse", severity,
                            finding, List.of(), Map.of(), Instant.now()));
                }
                for (String finding : reentrantIssues) {
                    structuredViolations.add(new Violation("StableValueMisuse", severity,
                            finding, List.of(), Map.of(), Instant.now()));
                }
        }

        private final List<String> contentionWarnings;
        private final int totalReads;
        private final int totalSets;

        StableValueMisuseReport(
                List<String> readBeforeSetIssues,
                List<String> doubleSetIssues,
                List<String> reentrantIssues,
                List<String> contentionWarnings,
                int totalReads,
                int totalSets) {
            this.readBeforeSetIssues = readBeforeSetIssues;
            this.doubleSetIssues = doubleSetIssues;
            this.reentrantIssues = reentrantIssues;
            this.contentionWarnings = contentionWarnings;
            this.totalReads = totalReads;
            this.totalSets = totalSets;
        }

        /**
         * {@return true if any correctness-affecting StableValue misuse was detected}
         */
        public boolean hasIssues() {
            return !readBeforeSetIssues.isEmpty()
                || !doubleSetIssues.isEmpty()
                || !reentrantIssues.isEmpty();
        }

        /**
         * {@return the read before set issues}
         */
        public List<String> getReadBeforeSetIssues() { return Collections.unmodifiableList(readBeforeSetIssues); }
        /**
         * {@return the double set issues}
         */
        public List<String> getDoubleSetIssues()      { return Collections.unmodifiableList(doubleSetIssues); }
        /**
         * {@return the reentrant issues}
         */
        public List<String> getReentrantIssues()      { return Collections.unmodifiableList(reentrantIssues); }
        /**
         * {@return the contention warnings}
         */
        public List<String> getContentionWarnings()   { return Collections.unmodifiableList(contentionWarnings); }
        /**
         * {@return the total reads}
         */
        public int          getTotalReads()           { return totalReads; }
        /**
         * {@return the total sets}
         */
        public int          getTotalSets()            { return totalSets; }

        /** {@return how bad the worst finding here is}, for its Violations and the report's label alike */
        private IssueSeverity severity() {
            if (!reentrantIssues.isEmpty() || !readBeforeSetIssues.isEmpty()) {
                return IssueSeverity.CRITICAL;
            }
            return doubleSetIssues.isEmpty() ? IssueSeverity.LOW : IssueSeverity.HIGH;
        }

        @Override
        public String toString() {
            if (!hasIssues() && contentionWarnings.isEmpty()) {
                return "StableValueMisuseReport: No StableValue misuse detected";
            }

            StringBuilder sb = new StringBuilder();

            if (!reentrantIssues.isEmpty() || !readBeforeSetIssues.isEmpty()) {
                sb.append(severity().format())
                  .append(": StableValue accessed before/while being set (will throw at runtime)\n");
            } else if (!doubleSetIssues.isEmpty()) {
                sb.append(severity().format())
                  .append(": StableValue set more than once (lost update / IllegalStateException)\n");
            } else {
                sb.append(severity().format())
                  .append(": StableValue usage warnings\n");
            }

            sb.append("  Reads=").append(totalReads)
              .append(", Sets=").append(totalSets).append("\n");

            ReportSections.appendSection(sb, "Read before set (NoSuchElementException risk)", readBeforeSetIssues);
            ReportSections.appendSection(sb, "Double set (lost update / IllegalStateException)", doubleSetIssues);
            ReportSections.appendSection(sb, "Reentrant orElseSet() computation", reentrantIssues);
            ReportSections.appendSection(sb, "Set contention (wasted supplier work)", contentionWarnings);

            sb.append("\n\n").append("=".repeat(60));
            sb.append("\n").append(getLearningContent());
            sb.append("=".repeat(60));

            return sb.toString();
        }

        private static String getLearningContent() {
            return """
                📚 LEARNING: StableValue (Java 25+, JEP 502)

                StableValue<T> is a deferred-immutable holder: unset at first, settable
                at most once, then treated as a true constant by the JVM. It replaces the
                double-checked-locking and holder-class idioms for thread-safe lazy init.

                Correct usage:
                  static final StableValue<Config> CONFIG = StableValue.of();

                  // Lazy, at-most-once, thread-safe:
                  Config c = CONFIG.orElseSet(() -> loadConfig());

                Common mistakes:
                  ✗ orElseThrow()/get() before the value is set → NoSuchElementException
                  ✗ setOrThrow() twice → IllegalStateException (or trySet drops the 2nd value)
                  ✗ orElseSet supplier that reads the same StableValue → reentrant deadlock
                  ✗ Many threads each computing a costly supplier to set one holder (only
                    one result is kept — make the supplier idempotent and side-effect-free)

                Rule of thumb:
                  • Set exactly once, via orElseSet(supplier), with a pure supplier.
                  • Never read before the set is guaranteed to have happened-before the read.
                """;
        }
    }
}
