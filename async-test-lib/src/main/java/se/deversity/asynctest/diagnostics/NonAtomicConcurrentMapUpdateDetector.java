package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import se.deversity.vibetags.annotations.AITestDriven;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;

/**
 * Detects non-atomic check-then-act compound operations on a {@link ConcurrentMap}.
 *
 * <p><strong>Why it matters.</strong> A {@link ConcurrentMap} makes each
 * <em>individual</em> operation atomic, which lulls callers into writing
 * compound sequences that are <em>not</em>:
 *
 * <pre>{@code
 * if (!map.containsKey(k)) {   // thread A and B both see "absent"
 *     map.put(k, compute());   // ...both put; one result is lost
 * }
 * }</pre>
 *
 * <p>or the read-modify-write variant:
 *
 * <pre>{@code
 * Value v = map.get(k);        // both read the same snapshot
 * map.put(k, v.withIncrement); // last writer wins; updates vanish
 * }</pre>
 *
 * <p>The thread-safe primitive that makes the operation atomic is
 * {@code putIfAbsent}, {@code computeIfAbsent}, {@code compute}, or {@code merge}.
 * This is distinct from {@link AtomicNonAtomicUpdateDetector} (which covers
 * {@code Atomic*} types) and from {@link ConcurrentMapComputeRecursionDetector}
 * (which covers re-entrancy <em>inside</em> {@code computeIfAbsent}).
 *
 * <p>Because the bug is a usage pattern rather than an object property, this
 * detector is cooperative: the code under test reports each non-atomic
 * check-then-act it performs via {@link #recordCheckThenAct}. The detector flags
 * a violation when two or more threads perform such a sequence against the same
 * map and key — the exact precondition for a lost update — and no one lock covered
 * every one of them. A compound operation inside a critical section every caller enters
 * is atomic in effect, so it is not reported. The map's own monitor counts with no
 * declaration ({@code synchronized (map)}); any other lock is seen only when declared
 * through {@code AsyncTestContext.holdingLock(...)} or woven by the agent, and a lock
 * the library never saw leaves the finding standing.
 *
 * <p>Callers that all put the very same instance lose nothing: the map ends as
 * {@code putIfAbsent} would leave it, and no caller holds a value the map dropped. A caller
 * that says what it put, through the overload taking the value, lets the detector excuse such
 * a site. The excuse is judged per round, as the sharing is: callers that each put their
 * round's one instance are not reported for putting a different one in another round, which
 * they never overlapped, while a round whose racing callers put two instances, or one of which
 * recorded no value, is. Values are compared by identity, not {@code equals}: two new empty
 * lists are equal, yet the one the map dropped loses whatever its caller adds to it next. So
 * equal immutable values built per caller, such as {@code "v" + i} or a {@code Long} outside the
 * boxing cache, are still reported; a caller that means one value passes one canonical instance.
 *
 * <p>A keyed pair the agent saw is graded by what its round's callers put after finding the key
 * absent (#1604, #1693). Equal values are a memoizing cache's race, a {@code PROMPT}. So are new
 * instances of a class with no {@code equals} of its own, such as Avro's {@code RecordReader} or a
 * statement cache's list of calls compared by identity, when the detector saw no change after the
 * put: a cache built one twice. Values that differ by their own {@code equals} or by an array's
 * content (two session tokens for one user), a value used after the put (a bare {@code Object} or
 * a lock, an atomic, a future, a synchronizer, an {@code Appendable}), and a JDK collection or map
 * whose size changed after the put (the multimap whose loser added to a list the map dropped)
 * lost an update: a {@code VERDICT}. The detector reads only a JDK collection's size, so a user
 * class such as {@code Counter { int n; }} whose loser goes on counting is a {@code PROMPT}: the
 * price of the rule.
 *
 * <p>With the agent attached, a check that names no key is paired too: {@code if (map.size() <
 * LIMIT) map.put(k, v)} overfills a bounded map, {@code if (map.isEmpty()) map.put(k, v)} seeds it
 * twice, and {@code if (map.size() > MAX) map.remove(oldest)} evicts twice, when two threads pass
 * the check together (#1249). Such a pair is reported when another thread's put or remove on the
 * map landed between one thread's check and its own put or remove, and no lock was held from the
 * check through the act. The agent cannot see whether the put depended
 * on the check, so the finding is graded {@code PROMPT}; a keyed pair stays {@code VERDICT}. See
 * {@link #agentSizeCheck}.
 *
 * <p>With the agent attached, a {@code get} or {@code containsKey} that found the key absent and
 * then a {@code putIfAbsent} of that key that was refused is counted too (#2008): the thread built
 * a value on its miss and another thread's won, so the loser's value was built for nothing. A
 * refusal of the instance the map already holds, of the key itself or of a box or an enum
 * constant built nothing and is not counted.
 * Micronaut's {@code RefreshScope.getOrCreate} built 16 beans for 16 threads, with 16
 * {@code @PostConstruct} calls. A cache of a cheap, pure value only builds it twice, and the agent
 * cannot see whether building had side effects, so the finding is a {@code MEDIUM}
 * {@code PROMPT}, one per map. See {@link #agentPutIfAbsent}.
 *
 * <p>With the agent attached, a member lost when another thread unlinks the live collection holding
 * it is reported too (#1955): a thread adds to a collection it read out of a concurrent map and reads
 * it back from the map, still mapped, and a conditional {@code remove(key, value)} then unlinks that
 * collection with the member still in it. netty-socketio's room {@code join} against a
 * {@code leave} that drops the room with {@code remove(room, Collections.emptySet())} loses members
 * this way. A member the compared value holds was discarded on purpose and is not counted, and so is
 * a member of a collection a removal compared with itself, unless the removing thread found it empty
 * through a woven {@code Queue.isEmpty} after its last read of the entry (#2115): a JDK queue
 * compares by identity, so {@code if (q.isEmpty()) map.remove(key, q)} is how an empty queue is
 * dropped, and an offer landing after the check is counted when it is still in the queue at
 * analysis, since a drainer that rechecks the queue it dropped takes it out. Graded
 * {@code PROMPT} at {@code HIGH}, one finding per map and key. See {@link #agentValueUnlinked}.
 * A member whose adder had not read the collection back when it was unlinked is judged at analysis
 * (#2101): if that thread never added under the key again after the add, as a join that finds its
 * collection gone and retries would, it is lost unless the code rechecks some other way, a
 * {@code MEDIUM} {@code PROMPT}. A {@code Hashtable} or a {@code synchronizedMap} over a JDK map
 * whose {@code get} has no effect is followed too (#2103, {@link #followsValuesOf}); it removes
 * under its own monitor, so against a removal that compares with an empty collection a read-back
 * waits for it and only a join with no recheck loses. One that follows its own emptiness check
 * (#2115) loses a confirmed member there as on a {@code ConcurrentMap}.
 *
 * <p>With the agent attached, a value put back over an invalidation is reported too (#1945): a
 * thread finds a key absent, another thread removes that key and finds nothing, or clears the map,
 * and the first thread then puts what it loaded. A load that read before the change leaves the old
 * value in the cache for good. A removal that found an entry is not counted, since an eviction is
 * one. The agent cannot see when the value was read, so the finding is a {@code MEDIUM}
 * {@code PROMPT}, one per map, on any {@code java.util.Map}.
 *
 * <p>With the agent attached, an entry a {@code clear} may throw away unseen is reported as well (#2013):
 * a thread walks a map, another thread puts a new entry in, and the first thread clears the map. The
 * agent cannot see what the walk was for, so the finding is a {@code MEDIUM} {@code PROMPT}, one per
 * place that clears. See {@link #agentClearing}.
 *
 * <p>Usage:
 * <pre>{@code
 * var d = new NonAtomicConcurrentMapUpdateDetector();
 * // inside the code path that does get/containsKey-then-put:
 * d.recordCheckThenAct(cache, userId, "lazy-cache-fill", Thread.currentThread());
 * }</pre>
 *
 * @since 1.7.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.OTHER, note = "Per (map,key) state in a ConcurrentHashMap with get-then-computeIfAbsent hot path; thread-id/name sets are ConcurrentHashMap.newKeySet().")
@AITestDriven(
    framework = {AITestDriven.Framework.JUNIT_5},
    coverageGoal = 80,
    testLocation = "src/test/java/se/deversity/asynctest/diagnostics/NonAtomicConcurrentMapUpdateDetectorTest.java"
)
public final class NonAtomicConcurrentMapUpdateDetector {

    /** Labels for objects the test gave no name, numbered per kind within this detector (#860). */
    private final UnnamedLabels unnamedLabels = new UnnamedLabels();

    /**
     * Per map, weakly by identity, the creations and successful removals of each key (#2033); a
     * map the count cannot judge maps to {@link #UNTRACKED}. Weak, so a map the test dropped takes
     * its keys with it (#1595).
     */
    private final Map<Object, ClaimMap> claims = new ConcurrentHashMap<>();
    private final java.lang.ref.ReferenceQueue<Object> collectedClaimMaps = new java.lang.ref.ReferenceQueue<>();
    /** Maps followed for #2033, untracked ones included; past this, a new map is not. */
    static final int MAX_CLAIM_MAPS = 256;
    /** Keys followed per map for #2033; past this, a new key is not. */
    static final int MAX_CLAIM_KEYS = 4096;
    /** The state of every map #2033 does not judge: one shared instance, so marking a map costs its key only. */
    private static final ClaimMap UNTRACKED = new ClaimMap("");

    /** One (map, key) site: its labels, the round in progress, and the round that lost a put. */
    private static final class State {
        final String mapLabel;
        final String key;
        final String operation;
        /** Where the map was first used, rendered once when the site is first seen; empty when unknown (#1993). */
        final String firstUse;

        /** The round in progress, replaced by the first caller of a later round. */
        private final AtomicReference<@Nullable RoundState> current = new AtomicReference<>();

        /** The first round whose callers raced and did not all put one instance; kept for the report. */
        private final AtomicReference<@Nullable RoundState> finding = new AtomicReference<>();

        State(String mapLabel, String key, String operation, String firstUse) {
            this.mapLabel = mapLabel;
            this.key = key;
            this.operation = operation;
            this.firstUse = firstUse;
        }

        /**
         * {@return the state of round {@code number}, started by the first caller in it}
         *
         * <p>A caller still recording from an older round joins the newer one, the direction that
         * can only add a finding, as {@link SelfGuard.RoundThreads} does. Only the round in
         * progress and the round a finding came from are kept, so memory does not grow with the
         * rounds.
         */
        RoundState roundFor(int number) {
            RoundState round = current.get();
            while (round == null || round.number < number) {
                RoundState next = new RoundState(number);
                if (current.compareAndSet(round, next)) {
                    return next;
                }
                round = current.get();
            }
            return round;
        }

        /** Keeps {@code round} as the finding when it raced and lost a put; the first one wins. */
        void judge(RoundState round) {
            if (finding.get() == null && round.sharedAndUnguarded() && !round.oneInstancePut()) {
                finding.compareAndSet(null, round);
            }
        }
    }

    /**
     * One round's check-then-acts on a site. The sharing verdict and the same-instance excuse are
     * both taken within the round (#833): rounds run one after another, so callers of different
     * rounds never overlapped, and what one round put says nothing about another round's race.
     */
    private static final class RoundState extends SelfGuard.ThreadTrackedInstance {
        /** Stands for a round whose callers put different instances, or where one said nothing. */
        private static final Object MIXED = new Object();

        final int number;

        /**
         * Whether a pair of this round was anything but a fill the agent saw on a miss: a check
         * that found the key present, or a hand-recorded check-then-act (#1604). Only moves from
         * false to true, so a round once a verdict stays one.
         */
        private volatile boolean notOnlyMissFills;

        /**
         * The one instance every caller of this round so far put, {@link #MIXED} once two differed
         * or one recorded no value, {@code null} before the first call. It only moves forward, from
         * {@code null} to one instance to {@code MIXED}, so a round once unexcused stays reported.
         */
        private final AtomicReference<@Nullable Object> putValue = new AtomicReference<>();

        RoundState(int number) {
            this.number = number;
        }

        /** Folds one caller's put into {@link #putValue}; a {@code null} value makes the round {@code MIXED}. */
        @SuppressWarnings("ReferenceEquality") // equal but distinct values are two puts (#827)
        void notePut(@Nullable Object value) {
            Object seen = putValue.get();
            while (true) {
                Object next = value == null || (seen != null && seen != value) ? MIXED : value; // NOPMD CompareObjectsWithEquals - one instance, by identity (#827)
                if (next == seen || putValue.compareAndSet(seen, next)) { // NOPMD CompareObjectsWithEquals - unchanged, nothing to publish
                    return;
                }
                seen = putValue.get();
            }
        }

        /** Stands for a round whose miss fills put unequal values, or where one put nothing. */
        private static final Object UNEQUAL = new Object();

        /**
         * The value every miss fill of this round so far put, by equality, {@link #UNEQUAL} once
         * two differed, {@code null} before the first (#1604). Moves only forward, like
         * {@link #putValue}.
         */
        private final AtomicReference<@Nullable Object> fillValue = new AtomicReference<>();

        /**
         * Set by a miss fill that grades the round a verdict whatever the others put (#1693): a
         * {@code null}, which says nothing; a value of a {@code java.util.concurrent.atomic}
         * class, which exists to be changed after the put, so a loser's later updates go into a
         * value the map dropped; or a collection or map whose size could not be read.
         */
        private volatile boolean changingFill;

        /**
         * Set by a miss fill whose value's class has an equality of its own, so two unequal fills
         * are two different values for one key rather than two instances of one (#1693).
         */
        private volatile boolean valueEqualFill;

        /**
         * The collections and maps put on a miss, newest first, each with its size at the put, so
         * analysis can tell a multimap's list that its putter went on to fill from a cached list
         * nobody changed (#1693). At most {@link #MAX_SIZED_FILLS}.
         */
        private volatile @Nullable SizedFill sizedFills;

        private static final java.util.concurrent.atomic.AtomicReferenceFieldUpdater<RoundState, @Nullable SizedFill> SIZED_FILLS =
                java.util.concurrent.atomic.AtomicReferenceFieldUpdater.newUpdater(RoundState.class, SizedFill.class, "sizedFills");

        /**
         * Notes one pair: whether it was a woven fill after a check that found the key absent, and
         * what it put, which a memoizing cache computes equal on every caller (#1604).
         */
        void noteFill(boolean missFill, @Nullable Object value) {
            if (!missFill) {
                notOnlyMissFills = true;
                return;
            }
            classifyFill(value);
            foldFill(value);
        }

        /** Records what kind of value a miss fill put, for {@link #fillGrade()} (#1693). */
        private void classifyFill(@Nullable Object value) {
            if (value == null) {
                changingFill = true;
                return;
            }
            switch (FILL_KINDS.get(value.getClass())) {
                case CHANGING -> changingFill = true;
                case VALUE -> valueEqualFill = true;
                case SIZED -> {
                    int size = sizeOf(value);
                    if (size < 0) {
                        changingFill = true;
                        return;
                    }
                    if (holdsValues(value)) {
                        valueEqualFill = true;
                    }
                    noteSized(value, size);
                }
                default -> { } // IDENTITY: the instance alone, judged at analysis
            }
        }

        /** Keeps a collection or map and its size; past {@link #MAX_SIZED_FILLS} the round keeps its verdict. */
        private void noteSized(Object value, int size) {
            while (true) {
                SizedFill head = sizedFills;
                int depth = head == null ? 0 : head.depth();
                if (depth >= MAX_SIZED_FILLS) {
                    changingFill = true; // a fill it cannot follow could be the one that changed
                    return;
                }
                if (SIZED_FILLS.compareAndSet(this, head, new SizedFill(value, size, head, depth + 1))) {
                    return;
                }
            }
        }

        /** {@return whether a collection or map put on a miss has changed size since its put} */
        private boolean sizedFillChanged() {
            for (SizedFill f = sizedFills; f != null; f = f.next()) {
                if (sizeOf(f.value()) != f.size()) {
                    return true;
                }
            }
            return false;
        }

        /** Folds one miss fill into {@link #fillValue}, by equality. */
        @SuppressWarnings("ReferenceEquality") // UNEQUAL is a sentinel
        private void foldFill(@Nullable Object value) {
            Object seen = fillValue.get();
            while (seen != UNEQUAL) { // NOPMD CompareObjectsWithEquals - sentinel
                Object next = value == null || (seen != null && !sameFill(seen, value)) ? UNEQUAL
                        : seen == null ? value : seen;
                if (next == seen || fillValue.compareAndSet(seen, next)) { // NOPMD CompareObjectsWithEquals - unchanged
                    return;
                }
                seen = fillValue.get();
            }
        }

        /** {@return whether two fills put equal values, arrays by content}; an {@code equals} that throws says no */
        private static boolean sameFill(Object a, Object b) {
            try {
                return Objects.deepEquals(a, b);
            } catch (RuntimeException unequal) {
                return false;
            }
        }

        /**
         * {@return how this round's race reads}: a verdict unless every pair was a woven fill on a
         * miss. Fills that all put an equal value are a memoizing cache's race, which costs a
         * second computation, or work the check decided done twice, which the agent cannot see
         * (#1604). Fills of new instances whose class has no equality of its own, with no change
         * afterwards the detector could see, read the same way, as a cache of built objects
         * (#1693). A fill used or changed afterwards, or of values that differ by their own
         * equality, is the verdict.
         */
        @SuppressWarnings("ReferenceEquality") // UNEQUAL is a sentinel
        FillGrade fillGrade() {
            Object fill = fillValue.get();
            if (notOnlyMissFills || fill == null || changingFill || sizedFillChanged()) {
                return FillGrade.VERDICT;
            }
            if (fill != UNEQUAL) { // NOPMD CompareObjectsWithEquals - sentinel
                return FillGrade.EQUAL_VALUES;
            }
            return valueEqualFill ? FillGrade.VERDICT : FillGrade.OWN_INSTANCES;
        }

        /** {@return whether every caller of this round said it put one and the same instance} */
        @SuppressWarnings("ReferenceEquality") // MIXED is a sentinel
        boolean oneInstancePut() {
            Object seen = putValue.get();
            return seen != null && seen != MIXED; // NOPMD CompareObjectsWithEquals - sentinel
        }
    }

    /** How a reported round's race is graded (#1604, #1693). */
    enum FillGrade {
        /** A lost update, or a check that decided other work: two callers kept different values. */
        VERDICT,
        /** Every caller found the key absent and put an equal value. */
        EQUAL_VALUES,
        /**
         * Every caller found the key absent and put a new instance of a class with no equality of
         * its own, with no change since that the detector could see: it reads a JDK collection's
         * size, never an object's fields.
         */
        OWN_INSTANCES
    }

    /** How many collections and maps put on a miss one round keeps, to see whether one changed. */
    static final int MAX_SIZED_FILLS = 16;

    /** A collection or map put on a miss, and its size at the put (#1693). */
    private record SizedFill(Object value, int size, @Nullable SizedFill next, int depth) { }

    /** What a value put on a miss says about the race, by its class (#1693). */
    private enum FillKind {
        /**
         * A value that exists to be used after the put: a lock or a bare {@code Object} sentinel,
         * an atomic, a future, a synchronizer, an {@code Appendable}, or a collection whose size
         * reading could run user code or block. Two callers holding two of them lost the update.
         */
        CHANGING,
        /** A JDK collection or map, whose size the detector reads at the put and at analysis. */
        SIZED,
        /** A class with an {@code equals} of its own, or an array: unequal fills are different values. */
        VALUE,
        /** A class compared by identity only: unequal fills are two instances, maybe of one value. */
        IDENTITY
    }

    /** Types whose instances are used after the put; a fill of one keeps the verdict. */
    private static final List<Class<?>> USED_AFTER_THE_PUT = List.of(
            java.util.concurrent.Future.class, java.util.concurrent.CompletionStage.class,
            java.util.concurrent.locks.Lock.class, java.util.concurrent.locks.ReadWriteLock.class,
            java.util.concurrent.locks.StampedLock.class, java.util.concurrent.locks.Condition.class,
            java.util.concurrent.Semaphore.class, java.util.concurrent.CountDownLatch.class,
            java.util.concurrent.CyclicBarrier.class, java.util.concurrent.Phaser.class,
            java.util.concurrent.Exchanger.class, Appendable.class);

    /** The {@link FillKind} of each class a miss fill put, read once per class. */
    private static final ClassValue<FillKind> FILL_KINDS = new ClassValue<>() {
        @Override
        protected FillKind computeValue(Class<?> type) {
            return fillKindOf(type);
        }
    };

    private static FillKind fillKindOf(Class<?> type) {
        if (type == Object.class) {
            return FillKind.CHANGING;
        }
        if (type.isArray()) {
            return FillKind.VALUE;
        }
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            if ("java.util.concurrent.atomic".equals(c.getPackageName())) {
                return FillKind.CHANGING;
            }
        }
        for (Class<?> used : USED_AFTER_THE_PUT) {
            if (used.isAssignableFrom(type)) {
                return FillKind.CHANGING;
            }
        }
        if (java.util.Collection.class.isAssignableFrom(type) || Map.class.isAssignableFrom(type)) {
            // A JDK collection's size() reads a field; another class's may load a lazy collection,
            // and a synchronized wrapper's waits for a monitor a timed-out worker may still hold.
            String name = type.getName();
            return name.startsWith("java.") && !name.startsWith("java.util.Collections$Synchronized")
                    ? FillKind.SIZED : FillKind.CHANGING;
        }
        try {
            return type.getMethod("equals", Object.class).getDeclaringClass() == Object.class
                    ? FillKind.IDENTITY : FillKind.VALUE;
        } catch (NoSuchMethodException | SecurityException | LinkageError unreadable) {
            // getMethod resolves every public signature, so a class naming an absent optional
            // dependency throws NoClassDefFoundError here: on a user's put, which must not fail.
            return FillKind.VALUE;
        }
    }

    /** How many elements of a collection put on a miss are read to tell its kind of equality. */
    private static final int ELEMENTS_SAMPLED = 4;

    /**
     * {@return whether a collection or map compares by what it holds}: a list of strings put by two
     * callers is two values, a list of calls compared by identity is two instances (#1693). Reads at
     * most {@link #ELEMENTS_SAMPLED} elements; one it cannot read says yes, which keeps the verdict.
     */
    private static boolean holdsValues(Object value) {
        try {
            Iterable<?> elements = value instanceof Map<?, ?> map ? map.entrySet() : (java.util.Collection<?>) value;
            int read = 0;
            for (Object element : elements) {
                if (read == ELEMENTS_SAMPLED) {
                    return false;
                }
                read++;
                if (element instanceof Map.Entry<?, ?> entry
                        ? isValue(entry.getKey()) || isValue(entry.getValue()) : isValue(element)) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException | StackOverflowError unreadable) {
            return true;
        }
    }

    private static boolean isValue(@Nullable Object element) {
        return element != null && FILL_KINDS.get(element.getClass()) != FillKind.IDENTITY;
    }

    /** {@return the size of a collection or map, or -1 when it cannot be read} */
    private static int sizeOf(Object value) {
        try {
            return value instanceof java.util.Collection<?> c ? c.size() : ((Map<?, ?>) value).size();
        } catch (RuntimeException | StackOverflowError unreadable) {
            return -1;
        }
    }

    /**
     * One check-then-act site: the map by identity, the key by the key's own equality, which is
     * how the map itself tells keys apart. Both used to be folded into a string, the map as its
     * identity hash and the key as {@code String.valueOf(key)}, so two maps whose hashes collided
     * shared sites, and {@code 1} and {@code "1"} - two keys of one map - read as one key reached
     * by two threads.
     */
    private record Site(IdentityKey map, @Nullable Object key) { }

    /**
     * Where a check on each map a pair has been recorded for ran, rendered once (#1993); an empty
     * string while it is still wanted. A map enters on its first recorded pair, so a check on any
     * other map costs one {@code isEmpty} or one lookup, and a wanted map reads one stack.
     */
    private final Map<IdentityKey, String> checkSites = new ConcurrentHashMap<>();

    private final Map<Site, State> sites = new ConcurrentHashMap<>();

    /**
     * Record that the calling thread performed a non-atomic check-then-act
     * (e.g. {@code containsKey}/{@code get} then {@code put}) against
     * {@code map} for {@code key}. The detector is not told what was put, so a site recorded
     * here is reported whatever every caller put; see
     * {@link #recordCheckThenAct(ConcurrentMap, Object, Object, String, Thread)}.
     *
     * @param map       the ConcurrentMap being mutated (null-safe)
     * @param key       the key involved (may be {@code null})
     * @param operation descriptive label for reports (may be {@code null})
     * @param thread    the thread performing the sequence
     */
    public void recordCheckThenAct(ConcurrentMap<?, ?> map, Object key, String operation, Thread thread) {
        recordCheckThenAct(map, key, null, operation, thread);
    }

    /**
     * Record a {@code containsKey}-then-{@code put} that puts {@code value} when {@code key} is
     * absent. When every caller of a round put the same instance, that round's race lost nothing
     * and is not reported.
     *
     * <p>Only for a value chosen without reading the map. After {@code v = map.get(k);
     * map.put(k, v + 1)} two callers putting one value is the lost update itself, and a check
     * that also decides other work, such as sending once, is a defect whatever is put: record
     * those with {@link #recordCheckThenAct(ConcurrentMap, Object, String, Thread)}. The detector
     * cannot tell those shapes from the absent-check one: it takes the caller's word for what was
     * put, so recording them here excuses a real lost update.
     *
     * @param map       the ConcurrentMap being mutated (null-safe)
     * @param key       the key involved (may be {@code null})
     * @param value     what the caller put, or would have put had the key been absent, compared
     *                  by identity; {@code null} says nothing and keeps the site reportable
     * @param operation descriptive label for reports (may be {@code null})
     * @param thread    the thread performing the sequence
     * @since 1.12.3
     */
    public void recordCheckThenAct(ConcurrentMap<?, ?> map, Object key, @Nullable Object value,
                                   String operation, Thread thread) {
        record(map, key, value, operation, thread, false, null);
    }

    /**
     * Records the check half of a check-then-act the agent saw: a woven {@code containsKey} or
     * {@code get} on a map whose own calls are each atomic.
     *
     * <p>Called by the agent's map hooks, never by a test body. Only the shapes that lose an update
     * on their own are kept: a key found absent, by either call, and a value read by {@code get},
     * which a following put may derive from. A {@code containsKey} that found the key decides an
     * overwrite, which loses nothing unless a third party removes the key in between, so it clears
     * the thread's pending check rather than setting one.
     *
     * @param map    the map, a {@code ConcurrentMap}, a {@code Hashtable} or a
     *               {@code Collections.synchronized*} wrapper
     * @param key    the key the check read
     * @param absent whether the check found the key absent
     * @param read   whether the check was a {@code get}, which hands the value to the caller
     * @since 1.13.2
     */
    public void agentCheck(Map<?, ?> map, @Nullable Object key, boolean absent, boolean read) {
        PendingCheck pending = pendingChecks.get();
        if (!absent && !read) {
            pending.clear();
            return;
        }
        if (!checkSites.isEmpty() && map != null) {
            noteCheckSite(map);
        }
        pending.map = map;
        pending.key = key;
        pending.read = read;
        pending.absent = absent;
        pending.round = SelfGuard.RoundThreads.roundNow();
    }

    /** What was put back over another thread's invalidation (#1945). */
    private final StaleWriteBack staleWriteBacks = new StaleWriteBack(unnamedLabels);

    /**
     * Records that a woven read of any map found {@code key} absent, the start of a stale
     * write-back (#1945). Unlike {@link #agentCheck}, for maps that do not synchronize themselves
     * too: a cache behind a lock of its own has the same window.
     *
     * @param map the map read, by identity
     * @param key the key found absent
     * @since 1.17.0
     */
    public void agentMissed(Map<?, ?> map, @Nullable Object key) {
        staleWriteBacks.missed(map, key);
        walks.leftOff(map);
    }

    /**
     * Records that the calling thread read {@code key} and found a value, or let the map compute
     * one, so its earlier miss of the key says nothing about what it puts next (#1945).
     *
     * @param map the map called, by identity
     * @param key the key called with
     * @since 1.17.0
     */
    public void agentMissSettled(Map<?, ?> map, @Nullable Object key) {
        staleWriteBacks.settled(map, key);
        walks.leftOff(map);
    }

    /**
     * Records that a woven lookup of {@code key} found a value: it settles a miss as
     * {@link #agentMissSettled} does (#1945), and is the walk's own work in a loop over the keys (#2013).
     *
     * @param map the map read, by identity
     * @param key the key found
     * @since 1.17.0
     */
    public void agentFound(Map<?, ?> map, @Nullable Object key) {
        staleWriteBacks.settled(map, key);
        walks.found(map, key);
    }

    /**
     * Records a woven {@code size}: the thread's next call, when it is a {@code clear}, bounds the
     * map and invalidates nothing (#1945).
     *
     * @param map the map asked, by identity
     * @since 1.17.0
     */
    public void agentSized(Map<?, ?> map) {
        staleWriteBacks.sized(map);
        walks.leftOff(map);
    }

    /**
     * Records that the calling thread stored a whole map into {@code map}, so none of its earlier
     * misses there says what it puts next (#1945).
     *
     * @param map the map written, by identity
     * @since 1.17.0
     */
    public void agentMissesSettled(Map<?, ?> map) {
        staleWriteBacks.settled(map);
        walks.leftOff(map);
    }

    /**
     * Records that a woven {@code remove} took an entry out, which settles a miss of the key (#1945)
     * and is no loss to a clear (#2013).
     *
     * @param map the map called, by identity
     * @param key the key removed
     * @since 1.17.0
     */
    public void agentRemoved(Map<?, ?> map, @Nullable Object key) {
        staleWriteBacks.settled(map, key);
        walks.removed(map, key);
    }

    /** What went with a clear that followed a walk of the map (#2013). */
    private final SnapshotThenClear walks = new SnapshotThenClear(unnamedLabels);

    /**
     * Records that the calling thread took a view of {@code map} or walks it, the start of a walk a
     * {@code clear} may end (#2013).
     *
     * @param map  the map walked, by identity
     * @param view its {@code keySet}, {@code values} or {@code entrySet}, {@code null} for a {@code forEach}
     * @since 1.17.0
     */
    public void agentWalked(Map<?, ?> map, @Nullable Object view) {
        walks.walked(map, view);
    }

    /**
     * Records what the calling thread took {@code view} for: when it is the map view it took last, the
     * walk of the map begins here if it iterates it, and is none if it asks for one element (#2013).
     *
     * @param view     any collection
     * @param iterates whether the call iterates it, rather than being a {@code contains}
     * @since 1.17.0
     */
    public void agentViewUsed(Object view, boolean iterates) {
        walks.used(view, iterates);
    }

    /**
     * Records that a conditional removal took an entry out, which is no loss to a clear (#2013).
     *
     * @param map the map called, by identity
     * @param key the key removed
     * @since 1.17.0
     */
    public void agentTaken(Map<?, ?> map, @Nullable Object key) {
        walks.removed(map, key);
    }

    /**
     * {@return what a woven store hands {@link #agentLate} when it adds an entry, or {@code null} when
     * no other thread walks {@code map}} Asked before the map is called.
     *
     * @param map the map about to be written, by identity
     * @since 1.17.0
     */
    public @Nullable Object agentStoring(Map<?, ?> map) {
        return walks.storing(map);
    }

    /**
     * {@return whether any thread walks {@code map}} Asked before an update that may remove an entry (#2013).
     *
     * @param map the map about to be updated, by identity
     * @since 1.17.0
     */
    public boolean agentIsWalked(Map<?, ?> map) {
        return walks.isWalked(map);
    }

    /**
     * {@return those of {@code keys} that {@code map} lacks, which a {@code putAll} is about to add (#2013)}
     * Empty for a map that cannot be asked without side effects.
     *
     * @param map  the map about to be written, by identity
     * @param keys the keys of the entries copied
     * @since 1.17.0
     */
    public List<Object> agentLacks(Map<?, ?> map, List<Object> keys) {
        return SnapshotThenClear.lacks(map, keys);
    }

    /**
     * Records that a store added an entry while other threads walked the map (#2013).
     *
     * @param underWay what {@link #agentStoring} answered before the call
     * @param map      the map written, by identity
     * @param key      the key added
     * @since 1.17.0
     */
    public void agentLate(Object underWay, Map<?, ?> map, @Nullable Object key) {
        walks.late(underWay, map, key);
    }

    /**
     * Records that the calling thread is about to clear {@code map}, and judges it against the
     * thread's walk of it (#2013).
     *
     * @param map the map cleared, by identity
     * @since 1.17.0
     */
    public void agentClearing(Map<?, ?> map) {
        walks.clearing(map);
    }

    /**
     * Records a woven {@code put}, or a {@code putIfAbsent} that stored, and judges it against the
     * calling thread's miss of the key (#1945).
     *
     * @param map    the map written, by identity
     * @param key    the key written
     * @param before what {@link #agentNow} answered before the map was called
     * @since 1.17.0
     */
    public void agentStored(Map<?, ?> map, @Nullable Object key, long before) {
        staleWriteBacks.stored(map, key, before);
    }

    /**
     * {@return the position the last invalidation of this run took, read before a store calls the
     * map, for {@link #agentStored}} A read only: every woven put makes it, and an update of one
     * counter there would order threads the code under test leaves racing.
     *
     * @since 1.17.0
     */
    public long agentNow() {
        return staleWriteBacks.now();
    }

    /**
     * {@return a new position in the order of this run's invalidations, taken before the map is
     * called, for {@link #agentInvalidated}}
     *
     * @since 1.17.0
     */
    public long agentPosition() {
        return staleWriteBacks.position();
    }

    /**
     * Records a woven {@code remove} that found nothing, or a {@code clear}, after it returned (#1945).
     *
     * @param map     the map invalidated, by identity
     * @param key     the key removed; not read for a clear
     * @param clear   whether the call was a {@code clear}
     * @param started what {@link #agentPosition} answered before the call
     * @since 1.17.0
     */
    public void agentInvalidated(Map<?, ?> map, @Nullable Object key, boolean clear, long started) {
        staleWriteBacks.invalidated(map, key, clear, started);
    }

    /**
     * Records a check that names no key, a woven {@code size} or {@code isEmpty} on a map whose own
     * calls are each atomic (#1249).
     *
     * <p>Called by the agent's map hooks, never by a test body. It is the check half of
     * {@code if (map.size() < LIMIT) map.put(k, v)}: the thread's next put or remove on the same
     * map, in the same round, completes the pair, and the pair is reported when another thread's put or remove
     * on the map landed between the two and no lock was held across them. A later keyed check does
     * not replace it, so {@code size} then {@code containsKey} then {@code put} is judged both ways.
     *
     * @param map     the map, a {@code ConcurrentMap}, a {@code Hashtable} or a
     *                {@code Collections.synchronized*} wrapper
     * @param isEmpty whether the check was {@code isEmpty}, for the report
     * @since 1.14.3
     */
    public void agentSizeCheck(Map<?, ?> map, boolean isEmpty) {
        if (map == null) return;
        KeylessState state = keyless.get(new IdentityKey(map));
        if (state == null) {
            String label = unnamedLabels.ofType(map);
            state = keyless.computeIfAbsent(new IdentityKey(map), k -> new KeylessState(label));
        }
        PendingCheck pending = pendingChecks.get();
        pending.keyless = state;
        pending.keylessWrites = state.writes.get();
        pending.keylessLocks = HeldLocks.intersect(null, map, true);
        pending.keylessRound = SelfGuard.RoundThreads.roundNow();
        pending.keylessIsEmpty = isEmpty;
    }

    /**
     * Counts a woven put or remove on {@code map} as a write a keyless check can be overtaken by,
     * and completes this thread's keyless check on the same map (#1249).
     */
    private void keylessAct(Map<?, ?> map, boolean remove) {
        KeylessState state = keyless.get(new IdentityKey(map));
        if (state == null) {
            return;
        }
        int writesBefore = state.writes.getAndIncrement();
        PendingCheck pending = pendingChecks.get();
        if (pending.keyless != state) { // NOPMD CompareObjectsWithEquals - one map's state
            return;
        }
        pending.keyless = null;
        if (writesBefore == pending.keylessWrites
                || pending.keylessRound != SelfGuard.RoundThreads.roundNow()
                || HeldLocks.intersect(pending.keylessLocks, map, true).length > 0) {
            return;
        }
        state.overtaken.incrementAndGet();
        state.threadNames.add(Thread.currentThread().getName());
        state.operation = (pending.keylessIsEmpty ? "isEmpty-then-" : "size-then-")
                + (remove ? "remove" : "put");
    }

    /**
     * Records the act half: a woven {@code put} or {@code remove} on {@code map}. It completes a
     * check-then-act when the calling thread's last check was on the same map, by identity, and
     * the same key, by the key's equality, in the same round; the check is consumed either way.
     * A completed pair is recorded with the value put, so a round whose callers all put one
     * instance is excused exactly as {@link #recordCheckThenAct(ConcurrentMap, Object, Object,
     * String, Thread)} excuses it, unless the value is a boxed primitive or an enum constant,
     * which is one instance only because its value is (#996).
     *
     * @param map    the map acted on
     * @param key    the key acted on
     * @param value  the value put, {@code null} for a remove
     * @param remove whether the act was a {@code remove}
     * @since 1.13.2
     */
    @SuppressWarnings("ReferenceEquality") // one map, by identity
    public void agentAct(Map<?, ?> map, @Nullable Object key, @Nullable Object value, boolean remove) {
        if (map != null && !keyless.isEmpty()) {
            keylessAct(map, remove);
        }
        PendingCheck pending = pendingChecks.get();
        Object checkedMap = pending.map;
        if (checkedMap == null) {
            return;
        }
        Object checkedKey = pending.key;
        boolean read = pending.read;
        boolean absent = pending.absent;
        int round = pending.round;
        pending.clear();
        if (checkedMap != map // NOPMD CompareObjectsWithEquals - one map, by identity
                || !Objects.equals(checkedKey, key)
                || round != SelfGuard.RoundThreads.roundNow()) {
            return;
        }
        // The put value goes along, so a round whose callers all put one instance is excused, as a
        // hand-recorded absent check is: callers that install a shared object after a get are
        // correct, and reporting them would be a false positive on an idiom. A boxed primitive or
        // an enum constant is not such a choice. It is one instance because the JVM caches small
        // boxes and an enum has one constant per value, so racers that read 0 and put 1, or saw
        // IDLE and put STARTED, look like they agreed on an object while an increment was lost or
        // both believe they started the job (#996). Those carry no value, like a remove, and are
        // never excused.
        // A put after a check that found the key absent is a fill on a miss (#1604): a memoizing
        // cache computes an equal value twice, and the agent cannot see whether the check also
        // decided other work, so such a round is graded a prompt rather than a verdict.
        record(map, key, remove || isValueConstant(value) ? null : value, label(read, remove),
                Thread.currentThread(), absent && !remove, remove ? null : value);
    }

    /**
     * Records a woven {@code putIfAbsent}. When the calling thread's last check was on the same map
     * and key, in the same round, and found the key absent, the check is consumed; when the call was
     * also refused, the thread built a value on that miss and another thread's won, so the loser's
     * value was built for nothing, as Micronaut's {@code RefreshScope.getOrCreate} built 16 beans
     * for 16 threads (#2008). A refusal of nothing the caller built is not counted: the very
     * instance the map holds (a class loaded once and cached), the key itself (an interner), and a
     * box or an enum constant (a claim such as {@code putIfAbsent(k, TRUE)}).
     *
     * @param map     the map the call was made on, matched by identity with the pending check
     * @param key     the key offered, matched by equality with the pending check
     * @param value   the value offered; the very instance {@code present}, the key or a box built nothing
     * @param present what the call returned: {@code null} when it stored {@code value}
     * @since 1.15.2
     */
    @SuppressWarnings("ReferenceEquality") // one map, one instance, by identity
    public void agentPutIfAbsent(Map<?, ?> map, @Nullable Object key, @Nullable Object value,
                                 @Nullable Object present) {
        PendingCheck pending = pendingChecks.get();
        if (pending.map != map // NOPMD CompareObjectsWithEquals - one map, by identity
                || !pending.absent || !Objects.equals(pending.key, key)
                || pending.round != SelfGuard.RoundThreads.roundNow()) {
            return;
        }
        boolean read = pending.read;
        pending.clear();
        if (present == null || present == value || value == key // NOPMD CompareObjectsWithEquals - nothing of its own built
                || isValueConstant(value)) {
            return;
        }
        LostBuilds lost = lostBuilds.get(IdentityKey.lookup(map));
        if (lost == null) {
            String label = unnamedLabels.ofType(map);
            String firstUse = SiteCapture.capture()
                    .map(at -> " (first lost at " + at.render() + ")").orElse("");
            lost = lostBuilds.computeIfAbsent(new IdentityKey(map), k -> new LostBuilds(label, firstUse));
        }
        lost.count.incrementAndGet();
        if (lost.keys.size() < LostBuilds.KEYS_SHOWN) {
            lost.keys.add(unnamedLabels.textOf(key));
        }
        lost.threadNames.add(Thread.currentThread().getName());
        if (!read) {
            lost.operation = "containsKey-then-putIfAbsent";
        }
    }

    /** One map whose {@code putIfAbsent} after a miss was refused: how often, on which keys and threads (#2008). */
    private static final class LostBuilds {
        /** How many keys a finding names; a test that races a fresh key every round names the first few. */
        static final int KEYS_SHOWN = 5;
        final String mapLabel;
        final String firstUse;
        final AtomicInteger count = new AtomicInteger();
        final Set<String> keys = ConcurrentHashMap.newKeySet();
        final Set<String> threadNames = ConcurrentHashMap.newKeySet();
        volatile String operation = "get-then-putIfAbsent";

        LostBuilds(String mapLabel, String firstUse) {
            this.mapLabel = mapLabel;
            this.firstUse = firstUse;
        }
    }

    /** The values built on a miss that lost their {@code putIfAbsent}, per map (#2008). */
    private final Map<IdentityKey, LostBuilds> lostBuilds = new ConcurrentHashMap<>();

    /** Renders where this thread's check on {@code map} runs, once per map that has a pair. */
    private void noteCheckSite(Map<?, ?> map) {
        String at = checkSites.get(IdentityKey.lookup(map));
        if (at != null && at.isEmpty()) {
            SiteCapture.capture().ifPresent(site ->
                    checkSites.replace(new IdentityKey(map), "", site.render()));
        }
    }

    /** {@return whether {@code value} is a box or an enum constant, whose identity is its value's} */
    private static boolean isValueConstant(@Nullable Object value) {
        return value instanceof Number || value instanceof Boolean || value instanceof Character
                || value instanceof Enum<?>;
    }

    /** {@return the report label for a check by get or containsKey and an act by put or remove} */
    private static String label(boolean read, boolean remove) {
        if (read) {
            return remove ? "get-then-remove" : "get-then-put";
        }
        return remove ? "containsKey-then-remove" : "containsKey-then-put";
    }

    /** The calling thread's last check the agent saw, waiting for the act that completes it. */
    private static final class PendingCheck {
        @Nullable Object map;
        @Nullable Object key;
        boolean read;
        /** Whether the pending check found the key absent. */
        boolean absent;
        int round;
        /** The map of the thread's last keyless check (#1249), {@code null} when none is pending. */
        @Nullable KeylessState keyless;
        /** That map's write count at the check. */
        int keylessWrites;
        /** The locks held at the check. */
        int[] keylessLocks = new int[0];
        int keylessRound;
        boolean keylessIsEmpty;

        void clear() {
            map = null;
            key = null;
        }
    }

    /**
     * Each thread's pending check. Per detector, so per run: a check left pending when a run ends
     * goes with the run's detector and cannot pair with the next run's act.
     */
    private final ThreadLocal<PendingCheck> pendingChecks = ThreadLocal.withInitial(PendingCheck::new);

    /**
     * One map a keyless check was made on (#1249): its woven writes, so a check can tell that one
     * landed after it, and the pairs another thread's write overtook.
     */
    private static final class KeylessState {
        final String label;
        final AtomicInteger writes = new AtomicInteger();
        final AtomicInteger overtaken = new AtomicInteger();
        final Set<String> threadNames = ConcurrentHashMap.newKeySet();
        volatile String operation = "size-then-put";

        KeylessState(String label) {
            this.label = label;
        }
    }

    /**
     * The maps a keyless check was made on. Empty until the first one, so a run that never checks a
     * size pays one {@code isEmpty} per woven put.
     */
    private final Map<IdentityKey, KeylessState> keyless = new ConcurrentHashMap<>();

    private void record(Map<?, ?> map, @Nullable Object key, @Nullable Object value,
                        String operation, Thread thread, boolean missFill,
                        @Nullable Object filled) {
        if (map == null || thread == null) return;
        Site site = new Site(new IdentityKey(map), key);
        State s = sites.get(site);
        if (s == null) {
            final String label = unnamedLabels.ofType(map);
            final String keyText = unnamedLabels.textOf(key);
            final String op = (operation != null) ? operation : "check-then-act";
            final String firstUse = SiteCapture.capture()
                    .map(at -> " (first used at " + at.render() + ")").orElse("");
            s = sites.computeIfAbsent(site, k -> new State(label, keyText, op, firstUse));
            checkSites.putIfAbsent(site.map(), "");
        }
        RoundState round = s.roundFor(SelfGuard.RoundThreads.roundNow());
        // Probed on the calling thread while it is still inside the compound operation; the
        // explicit thread parameter is attribution only.
        round.noteAccess(map, thread);
        round.noteFill(missFill, filled);
        round.notePut(value);
        // Both halves only move towards a finding, so whichever caller completes the pair sees it.
        s.judge(round);
    }
    // ---- #1955: a member lost when another thread unlinks the live collection holding it ----

    /** How many collections held as concurrent-map values one run follows. */
    static final int MAX_HELD_VALUES = 4096;
    /** How many threads' marks one followed collection keeps. */
    static final int MAX_MARKS = 256;
    /** How many lost members one finding names; the count stays exact. */
    static final int MAX_LOST_SHOWN = 8;

    /**
     * Set once this detector saw a collection as a concurrent map's value, so a woven {@code add}
     * on any other collection costs one volatile read until then.
     */
    private volatile boolean valuesWatched;

    /** One thread's last add to a followed collection and its last read of it out of the map. */
    private static final class Mark {
        final String threadName;
        volatile long addOrder;
        volatile @Nullable Object added;
        volatile long readOrder;
        /**
         * The number this thread's last woven {@code isEmpty} that found the collection empty took
         * before it asked (#2115), or 0 once the thread found it holding something since, through a
         * later {@code isEmpty}, a {@code poll} or {@code peek} that returned an element, or an add of
         * its own.
         */
        volatile long emptyOrder;
        /** The round {@link #emptyOrder} was taken in: a check from an earlier round decides nothing. */
        volatile int emptyRound;
        /** This thread's last add under the key the collection was read under (#2101), once it added. */
        volatile java.util.concurrent.atomic.@Nullable AtomicLong keyAdds;

        Mark(String threadName) {
            this.threadName = threadName;
        }
    }

    /** A collection read out of a concurrent map: where it was mapped, and each thread's marks. */
    private static final class Held {
        final Site site;
        final String mapLabel;
        /** Keyed by the thread itself, not its id, which would box on every call. */
        final Map<Thread, Mark> marks = new ConcurrentHashMap<>();
        /** Claimed by the one unlink that judges this collection. */
        final java.util.concurrent.atomic.AtomicBoolean judged = new java.util.concurrent.atomic.AtomicBoolean();
        /**
         * Set once the collection was read under a second map or key: a read-back through the other
         * one confirms nothing about the entry a removal unlinks, so it is never judged.
         */
        volatile boolean aliased;
        /** Every thread's last add under the key this collection was first read under (#2101). */
        final @Nullable KeyAdds adds;

        Held(Site site, String mapLabel, @Nullable KeyAdds adds) {
            this.site = site;
            this.mapLabel = mapLabel;
            this.adds = adds;
        }

        /** {@return the calling thread's mark, or {@code null} once {@link #MAX_MARKS} threads have one} */
        @Nullable Mark markOf(Thread thread) {
            Mark mark = marks.get(thread);
            if (mark != null) return mark;
            if (marks.size() >= MAX_MARKS) return null;
            return marks.computeIfAbsent(thread, t -> new Mark(t.getName()));
        }

        /** {@return whether this collection was first read under {@code map} and {@code key}} */
        @SuppressWarnings("ReferenceEquality") // the map by identity, as Site keys it
        boolean at(Map<?, ?> map, @Nullable Object key) {
            if (site.map().referent() != map) return false; // NOPMD CompareObjectsWithEquals - the map by identity
            try {
                return Objects.equals(site.key(), key);
            } catch (RuntimeException unreadable) {
                return false;
            }
        }
    }

    /**
     * Each thread's last add to any followed collection read under one key (#2101), numbered with
     * the other adds and the removals. A join that finds its collection gone and retries adds
     * under the key again; a thread that only reads the key, as a leave does, adds nothing.
     */
    private static final class KeyAdds {
        /**
         * One cell per adding thread. A pending member holds its cell itself, so a dead thread's
         * entry can leave the map when it fills without losing an add made before it died.
         */
        final Map<Thread, java.util.concurrent.atomic.AtomicLong> last = new ConcurrentHashMap<>();
        /** Set once {@link #MAX_ADDERS} live threads have a cell, so a full key is not rescanned. */
        volatile boolean full;

        /** {@return the calling thread's cell, made on its first add, or {@code null} when full} */
        java.util.concurrent.atomic.@Nullable AtomicLong cellOf(Thread thread) {
            java.util.concurrent.atomic.AtomicLong at = last.get(thread);
            if (at != null || full) return at;
            if (last.size() >= MAX_ADDERS) {
                last.keySet().removeIf(t -> !t.isAlive());
                if (last.size() >= MAX_ADDERS) {
                    full = true;
                    return null;
                }
            }
            return last.computeIfAbsent(thread, t -> new java.util.concurrent.atomic.AtomicLong(-1));
        }
    }

    /** How many live adders one key follows; dead ones leave when it fills. */
    static final int MAX_ADDERS = 4096;

    /**
     * A member left in an unlinked collection by an add its thread had not read back when the
     * collection was judged (#2101). Whether it is lost is decided at analysis: an adder that added
     * under the key again after its add retried, as a join that rechecks does.
     */
    private record Unchecked(Site site, String mapLabel, java.util.concurrent.atomic.AtomicLong adderLastAdd,
                             long addedAt, Object member, String adder, String remover,
                             java.util.@Nullable Collection<?> kept) {
    }

    /**
     * A member a removal decided on an emptiness check left in the queue it unlinked (#2115), with
     * that queue: it is lost only if it is still there at analysis, since a drainer that rechecks
     * the queue it dropped takes it out. Holds the queue until then, up to {@link #MAX_UNCHECKED}.
     */
    private record Deferred(Site site, String mapLabel, java.util.Collection<?> queue, Object member,
                            String adder, String remover) {
    }

    /** How many unchecked members one run keeps for analysis. */
    static final int MAX_UNCHECKED = 4096;

    /**
     * The adds under each key a followed collection was read under (#2101), per map then key, up to
     * {@link #MAX_HELD_VALUES} keys. A null key is not followed; a map that orders
     * its keys with a comparator is left out, since {@code equals} does not say which keys it holds
     * as one.
     */
    private final Map<IdentityKey, Map<Object, KeyAdds>> keyAdds = new ConcurrentHashMap<>();
    private final AtomicInteger keysFollowed = new AtomicInteger();
    private final java.util.Queue<Unchecked> unchecked = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final AtomicInteger uncheckedCount = new AtomicInteger();
    private final java.util.Queue<Deferred> deferred = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final AtomicInteger deferredCount = new AtomicInteger();

    /**
     * {@return the adds under {@code key} in {@code map}, made on first use, or {@code null} for a
     * key that cannot be followed} Called once per collection the detector starts following.
     */
    private @Nullable KeyAdds addsOf(Map<?, ?> map, @Nullable Object key) {
        if (key == null || (map instanceof java.util.SortedMap<?, ?> sorted && sorted.comparator() != null)) return null;
        try {
            Map<Object, KeyAdds> byKey = keyAdds.get(IdentityKey.lookup(map));
            if (byKey == null) {
                byKey = keyAdds.computeIfAbsent(new IdentityKey(map), k -> new ConcurrentHashMap<>());
            }
            KeyAdds adds = byKey.get(key);
            if (adds == null) {
                if (keysFollowed.get() >= MAX_HELD_VALUES) return null;
                adds = byKey.computeIfAbsent(key, k -> {
                    keysFollowed.incrementAndGet();
                    return new KeyAdds();
                });
            }
            return adds;
        } catch (RuntimeException | StackOverflowError unhashable) { // a user key whose hashCode or equals throws
            return null;
        }
    }

    /** One map and key that lost members: the exact count and the first few named. */
    private static final class LostSite {
        final String mapLabel;
        final String key;
        final AtomicInteger count = new AtomicInteger();
        final List<String> shown = new java.util.concurrent.CopyOnWriteArrayList<>();
        /** Lost to a removal that compared the collection without the member. */
        boolean compared;
        /** Lost to a removal of the same queue after an emptiness check (#2115). */
        boolean emptied;

        LostSite(String mapLabel, String key) {
            this.mapLabel = mapLabel;
            this.key = key;
        }
    }

    /**
     * The collections followed, keyed weakly: following one never keeps it alive, so a map that
     * holds its values weakly behaves as it would without the agent.
     */
    private final Map<Object, Held> heldValues = new ConcurrentHashMap<>();
    private final java.lang.ref.ReferenceQueue<Object> collectedValues = new java.lang.ref.ReferenceQueue<>();
    /** Collections not followed because {@link #MAX_HELD_VALUES} were. */
    private final AtomicInteger heldDropped = new AtomicInteger();
    /** Orders every thread's adds, reads and removals; a smaller number came first. */
    private final java.util.concurrent.atomic.AtomicLong valueOrder = new java.util.concurrent.atomic.AtomicLong();
    private final Map<Site, LostSite> lostSites = new ConcurrentHashMap<>();

    /**
     * {@return whether a collection held as {@code map}'s value is followed for a member a
     * conditional removal loses (#1955, #2103)}
     *
     * <p>The check reads the entry once before the removal, so only a map whose {@code get} has no
     * effect qualifies: a JDK {@code ConcurrentMap}, the JDK's own {@code Hashtable}, and a
     * {@code Collections.synchronizedMap} wrapper over a {@code HashMap}, a {@code TreeMap} in
     * natural order, an {@code EnumMap}, a {@code Hashtable} or a {@code LinkedHashMap} read to be in
     * insertion order (#2103), each of the exact class. An access-ordered {@code LinkedHashMap} is
     * left out, since there a {@code get} reorders, and so is one whose order cannot be read, where
     * it may; a cache refreshes its entry; a subclass's {@code get} may do anything. A wrapper is recognised only once the
     * agent has opened {@code java.util} to this library. Called by the agent's map hooks.
     *
     * @param map the map a hook was handed
     * @since 1.15.3
     */
    public static boolean followsValuesOf(Map<?, ?> map) {
        Class<?> type = map.getClass();
        if (map instanceof ConcurrentMap) {
            return type.getClassLoader() == null;
        }
        if (type == java.util.Hashtable.class) {
            return true;
        }
        if (!SynchronizedMutexes.isMapWrapper(map)) {
            return false;
        }
        Map<?, ?> backing = SynchronizedMutexes.backingMapOf(map);
        return backing != null && getHasNoEffect(backing);
    }

    /**
     * {@return the monitor to hold across the read before a conditional removal on {@code map}
     * and the removal itself, or {@code null} for a map that needs none (#2103)}
     *
     * <p>A {@code Hashtable} or {@code synchronizedMap} removes under its own monitor; holding it
     * across the read makes the entry read the one the removal unlinks, as a
     * {@code ConcurrentMap}'s removal of the value it was handed is. Called by the agent's map
     * hooks, after {@link #followsValuesOf} answered {@code true}.
     *
     * @param map a map {@link #followsValuesOf} follows
     * @since 1.15.3
     */
    public static @Nullable Object removalMonitorOf(Map<?, ?> map) {
        if (map instanceof ConcurrentMap) {
            return null;
        }
        return map.getClass() == java.util.Hashtable.class ? map : SynchronizedMutexes.mapMutexOf(map);
    }

    /**
     * {@return whether a {@code get} on {@code backing} only reads, and its keys are told apart by
     * {@code equals}, as the adds under a key are kept} A {@code TreeMap} with a comparator and an
     * {@code IdentityHashMap} hold as one key what {@code equals} does not.
     */
    private static boolean getHasNoEffect(Map<?, ?> backing) {
        Class<?> type = backing.getClass();
        return type == java.util.HashMap.class || type == java.util.EnumMap.class
                || type == java.util.Hashtable.class
                || (type == java.util.LinkedHashMap.class
                        && SelfGuard.LinkedHashMapOrder.ofOpened(backing) == SelfGuard.LinkedHashMapOrder.INSERTION)
                || (type == java.util.TreeMap.class && backing instanceof java.util.SortedMap<?, ?> sorted
                        && sorted.comparator() == null);
    }

    /**
     * Records a collection the calling thread read out of a followed map (#1955, #2103). A thread that
     * adds a member and then reads the same collection back has confirmed it is still mapped, which
     * is how netty-socketio's {@code join} checks for a concurrent {@code leave}.
     *
     * @param map   the map read
     * @param key   the key read
     * @param value what the map held; anything but a collection is ignored
     * @since 1.15.2
     */
    public void agentValueSeen(Map<?, ?> map, @Nullable Object key, @Nullable Object value) {
        if (map == null || !(value instanceof java.util.Collection<?>)) return;
        Held held = heldValues.get(IdentityKey.lookup(value));
        if (held == null) {
            purgeCollected();
            if (heldValues.size() >= MAX_HELD_VALUES) {
                heldDropped.incrementAndGet();
                return;
            }
            String label = unnamedLabels.ofType(map);
            Site site = new Site(new IdentityKey(map), key);
            KeyAdds adds = addsOf(map, key);
            held = heldValues.computeIfAbsent(new IdentityKey.Weak(value, collectedValues), k -> new Held(site, label, adds));
            valuesWatched = true;
        } else if (!held.aliased && !held.at(map, key)) {
            held.aliased = true;
        }
        Mark mark = held.markOf(Thread.currentThread());
        if (mark != null) {
            mark.readOrder = valueOrder.incrementAndGet();
        }
    }

    /** Drops the entries of collections the garbage collector took. */
    private void purgeCollected() {
        for (java.lang.ref.Reference<?> gone = collectedValues.poll(); gone != null; gone = collectedValues.poll()) {
            heldValues.remove(gone);
        }
    }

    /**
     * Records a woven {@code add} to a collection, before it stores (#1955); only one held as a
     * concurrent map's value is followed. Numbered before the store, so a removal judged while the
     * element is already in finds this add, not an older confirmed one of an equal element; an add
     * that turns out to change nothing only makes a finding less likely.
     *
     * @param collection the collection added to
     * @param element    what is being added
     * @since 1.15.2
     */
    public void agentElementAdding(java.util.Collection<?> collection, @Nullable Object element) {
        if (!valuesWatched || collection == null) return;
        Held held = heldValues.get(IdentityKey.lookup(collection));
        if (held == null) return;
        Mark mark = held.markOf(Thread.currentThread());
        if (mark == null) return;
        java.util.concurrent.atomic.AtomicLong cell = mark.keyAdds;
        if (cell == null && held.adds != null) {
            cell = held.adds.cellOf(Thread.currentThread());
            mark.keyAdds = cell;
        }
        long order = valueOrder.incrementAndGet();
        mark.emptyOrder = 0; // its own add after its emptiness check: the check no longer holds (#2115)
        mark.added = element;
        mark.addOrder = order;
        if (cell != null) cell.set(order); // an add under the key again excuses this thread's earlier unread ones (#2101)
    }

    /**
     * Drops the calling thread's pending check when it is on {@code map} and {@code key}: a woven
     * {@code replace(k, old, new)} that went through (#2095). A compare-and-swap is the fix for a
     * check-then-act, so the {@code get} of its retry loop must not pair with a later write of the
     * key; a pending check on another map or key is left as it is.
     *
     * @param map the map the swap was made on, matched by identity
     * @param key the key swapped, matched by equality
     * @since 1.15.2
     */
    @SuppressWarnings("ReferenceEquality") // one map, by identity
    public void agentCheckSettled(Map<?, ?> map, @Nullable Object key) {
        PendingCheck pending = pendingChecks.get();
        if (pending.map == map && Objects.equals(pending.key, key)) { // NOPMD CompareObjectsWithEquals - one map, by identity
            pending.clear();
        }
    }

    /**
     * {@return a number for a woven {@code isEmpty} about to ask {@code collection}, ordered with every
     * add and read, or {@code -1} when the collection is not one held as a concurrent map's value}
     * Taken before the call (#2115): an add numbered after it that is in the collection when a
     * removal unlinks it was stored after the call read the collection, since the call found it empty.
     *
     * @param collection the collection about to be asked
     * @since 1.15.3
     */
    public long agentEmptinessChecking(java.util.Collection<?> collection) {
        if (!valuesWatched || collection == null || heldValues.get(IdentityKey.lookup(collection)) == null) {
            return -1;
        }
        return valueOrder.incrementAndGet();
    }

    /**
     * Records what the calling thread learned about whether a collection is empty (#2115); only one
     * held as a concurrent map's value is followed. A thread that finds its queue empty and then
     * drops it with {@code remove(key, queue)} meant to drop an empty queue, as
     * {@code remove(key, emptySet())} does for a set: the queue compares by identity, so the
     * removal cannot say so itself. An answer that it holds something, from {@code isEmpty}, or a
     * {@code poll} or {@code peek} that returned an element, withdraws the thread's earlier check.
     *
     * @param collection the collection asked
     * @param empty      whether it was found empty
     * @param checkedAt  the number {@link #agentEmptinessChecking} gave before an {@code isEmpty};
     *                   ignored when {@code empty} is false
     * @since 1.15.3
     */
    public void agentEmptinessSeen(java.util.Collection<?> collection, boolean empty, long checkedAt) {
        if (!valuesWatched || collection == null || (empty && checkedAt < 0)) return;
        Held held = heldValues.get(IdentityKey.lookup(collection));
        if (held == null) return;
        Thread me = Thread.currentThread();
        if (!empty) {
            Mark mark = held.marks.get(me); // a false answer starts nothing, so it makes no mark
            if (mark != null) mark.emptyOrder = 0;
            return;
        }
        Mark mark = held.markOf(me);
        if (mark != null) {
            mark.emptyRound = SelfGuard.RoundThreads.roundNow();
            mark.emptyOrder = checkedAt;
        }
    }

    /**
     * Records a woven {@code addAll} to a collection, right before it stores (#2102), as one add of
     * its first element: a thread keeps one add, and the batch goes in together. The source is read
     * only when the collection is followed, so an {@code addAll} anywhere else iterates nothing
     * extra; whatever reading it throws is dropped, and the call itself reports it.
     *
     * @param collection the collection added to
     * @param elements   what is being added
     * @since 1.15.2
     */
    public void agentElementsAdding(java.util.Collection<?> collection, java.util.@Nullable Collection<?> elements) {
        if (!valuesWatched || collection == null || elements == null
                || heldValues.get(IdentityKey.lookup(collection)) == null) {
            return;
        }
        Object first;
        try {
            java.util.Iterator<?> it = elements.iterator();
            if (!it.hasNext()) {
                return;
            }
            first = it.next();
        } catch (RuntimeException unreadable) { // NOPMD AvoidCatchingGenericException - the caller's addAll reports it
            return;
        }
        agentElementAdding(collection, first);
    }

    /**
     * {@return a number for a conditional removal about to run, ordered with every add and read, or
     * {@code -1} while no collection is followed} The hook takes it before it reads the live entry.
     *
     * @since 1.15.2
     */
    public long agentRemovalStarts() {
        return valuesWatched ? valueOrder.incrementAndGet() : -1;
    }

    /**
     * Records that a successful conditional {@code remove(key, value)}, numbered {@code startedAt}
     * by {@link #agentRemovalStarts}, unlinked {@code removed} from {@code map} (#1955), and counts
     * each member still in it whose adder read the collection back from the map after adding it:
     * that thread took the member as mapped, and the map no longer holds it. netty-socketio's
     * {@code leave} compares the live set with an empty one and then unlinks it, so a {@code join}
     * whose add lands between the comparison and the unlink, and whose recheck reads the set before
     * the unlink, is lost. A join whose recheck ran after the unlink saw the set gone and retried,
     * so its add follows its last read and stays silent.
     *
     * <p>Only a member {@code expected}, the value the removal compared against, does not hold is
     * counted: {@code remove(key, liveSet)} discards its members on purpose, while
     * {@code remove(key, Collections.emptySet())} meant to drop an empty collection. The exception is
     * a thread that found the live collection empty through {@link #agentEmptinessSeen} after its
     * last read of the entry, in the same round and with no {@code poll}, {@code peek} or add of its
     * own since (#2115): its {@code remove(key, liveQueue)} meant to drop an empty queue, so each
     * member added after that check is judged as if the removal compared with an empty one, and is
     * counted at {@link #analyze} only while it is still in the queue. And only one
     * added after the removal started: an earlier add was in the collection when the map compared
     * it, so the removal would have refused, unless the add's mark is stale or another collection
     * was swapped in under the key between the hook's read of the entry and the removal. A member
     * whose adder has not read the collection back yet is kept for {@link #analyze} (#2101), which
     * counts it unless that thread added under the key again after its add.
     *
     * @param map       the map the entry was removed from
     * @param key       the key removed
     * @param removed   the collection the entry held, as the hook read it before the removal
     * @param expected  the value the removal compared the entry with
     * @param startedAt the removal's number from {@link #agentRemovalStarts}
     * @since 1.15.2
     */
    @SuppressWarnings("ReferenceEquality") // the live collection itself, by identity
    public void agentValueUnlinked(Map<?, ?> map, @Nullable Object key, @Nullable Object removed,
                                   @Nullable Object expected, long startedAt) {
        if (!valuesWatched || startedAt < 0
                || !(removed instanceof java.util.Collection<?> collection)
                || !(expected instanceof java.util.Collection<?> compared)) return;
        // Judged while still followed, and dropped after: an add landing during the judgement must
        // still find its collection to be numbered.
        Held held = heldValues.get(IdentityKey.lookup(removed));
        if (held == null) return;
        long since = startedAt;
        java.util.Collection<?> against = compared;
        if (removed == expected) { // NOPMD CompareObjectsWithEquals - the live collection itself
            // A discard on purpose, unless this thread found it empty after its last read of the
            // entry: then it meant to drop an empty collection, and members added since are lost (#2115).
            Mark mine = held.marks.get(Thread.currentThread());
            if (mine == null) return;
            long empty = mine.emptyOrder;
            if (empty == 0 || empty < mine.readOrder || mine.emptyRound != SelfGuard.RoundThreads.roundNow()) return;
            since = empty;
            against = java.util.Collections.emptySet();
        }
        if (!held.judged.compareAndSet(false, true)) return;
        try {
            if (!held.aliased && held.at(map, key)) {
                judgeUnlinked(held, collection, against, since, against != compared); // NOPMD CompareObjectsWithEquals - which rule chose it
            }
        } finally {
            heldValues.remove(new IdentityKey(removed), held);
        }
    }

    /**
     * Counts each member of an unlinked collection whose adder confirmed it mapped (#1955), then
     * keeps each other member added after the removal began for analysis (#2101). Confirmed marks go
     * first, so an unread add of an equal member never hides a confirmed one. After an emptiness
     * check ({@code emptied}, #2115) the confirmed members are kept for analysis too, with the
     * collection: a drainer that rechecks the queue it dropped takes them out, so only a member still
     * in it once the run is over is lost.
     */
    private void judgeUnlinked(Held held, java.util.Collection<?> collection, java.util.Collection<?> compared,
                               long startedAt, boolean emptied) {
        String remover = Thread.currentThread().getName();
        List<Object> counted = new ArrayList<>(2);
        List<Mark> unread = null;
        for (Mark mark : held.marks.values()) {
            Object member = mark.added;
            // Membership first, the numbers after: an add is numbered before it stores, so once the
            // collection holds the member, the add that put it there is already numbered. Read the
            // other way round, a re-add landing in between passes under an older, confirmed number.
            if (member == null || !holds(collection, member, false) || holds(compared, member, true)) continue;
            long added = mark.addOrder;
            if (added < startedAt) continue;
            if (added > mark.readOrder) {
                if (mark.keyAdds != null) {
                    if (unread == null) unread = new ArrayList<>(2);
                    unread.add(mark);
                }
                continue;
            }
            if (holdsEqual(counted, member)) continue;
            counted.add(member);
            if (emptied) {
                if (deferredCount.getAndIncrement() < MAX_UNCHECKED) {
                    deferred.add(new Deferred(held.site, held.mapLabel, collection, member, mark.threadName, remover));
                }
                continue;
            }
            LostSite site = lostSites.get(held.site);
            if (site == null) {
                site = lostSites.computeIfAbsent(held.site,
                        s -> new LostSite(held.mapLabel, unnamedLabels.textOf(s.key())));
            }
            site.count.incrementAndGet();
            if (site.shown.size() < MAX_LOST_SHOWN) {
                site.shown.add("'" + unnamedLabels.textOf(member) + "' added by thread '" + mark.threadName
                        + "', unlinked by thread '" + remover + "'");
            }
        }
        if (unread == null) return;
        for (Mark mark : unread) {
            // Not read back yet: lost only if its adder never adds under the key again (#2101).
            Object member = mark.added;
            java.util.concurrent.atomic.AtomicLong cell = mark.keyAdds;
            if (member == null || cell == null || holdsEqual(counted, member)) continue;
            counted.add(member);
            if (uncheckedCount.getAndIncrement() < MAX_UNCHECKED) {
                unchecked.add(new Unchecked(held.site, held.mapLabel, cell, mark.addOrder, member,
                        mark.threadName, remover, emptied ? collection : null));
            }
        }
    }

    /**
     * {@return whether {@code collection} holds {@code member}}, or {@code unreadable} when asking
     * throws: an unreadable collection the member was lost from says no, an unreadable compared
     * value says yes, so either way the member is not counted
     */
    private static boolean holds(java.util.Collection<?> collection, Object member, boolean unreadable) {
        try {
            return collection.contains(member);
        } catch (RuntimeException e) {
            return unreadable;
        }
    }

    /** {@return whether {@code members} holds one equal to {@code member}}; an {@code equals} that throws says yes */
    private static boolean holdsEqual(List<Object> members, Object member) {
        for (Object seen : members) {
            try {
                if (seen.equals(member)) return true;
            } catch (RuntimeException unreadable) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@return the round a creation or removal about to happen belongs to (#2033)}, read before the
     * map is called, so a thread paused between the call and its count still counts in the round
     * the call ran in.
     *
     * @since 1.17.0
     */
    public int claimRound() {
        return SelfGuard.RoundThreads.roundNow();
    }

    /**
     * Counts a creation or a successful removal of {@code key} on {@code map} in {@code round}
     * (#2033): a {@code putIfAbsent} that stored, a {@code put} that found nothing, a
     * {@code remove(key, value)} that answered {@code true}, a {@code remove(key)} that returned a
     * value. Each removal needs an entry, so in a correct map a key's removals in one round
     * outnumber its creations by at most the one entry there when the round began. A key whose
     * round broke that is judged when the key is next counted in a later round, or at
     * {@link #analyze()}, and only once a counted call has created it in this run: a key whose
     * entries come only from calls this count cannot see (a cache's own loader, a thread outside the
     * run) would otherwise read as removed from nothing. Never throws: a key's own {@code hashCode}
     * or {@code equals} that fails here drops the count.
     *
     * @param map     the map, by identity
     * @param key     the key, by equality
     * @param removed whether the entry was removed, rather than created
     * @param round   the round {@link #claimRound()} returned before the map was called
     * @since 1.17.0
     */
    public void agentClaim(Map<?, ?> map, @Nullable Object key, boolean removed, int round) {
        if (key == null) {
            return;
        }
        try {
            ClaimMap held = claims.get(IdentityKey.lookup(map));
            if (held == null) {
                held = register(map, false);
            }
            if (held == null || held.untracked) {
                return;
            }
            Claims counts = held.keys.get(key);
            if (counts == null) {
                if (held.keys.size() >= MAX_CLAIM_KEYS) {
                    return;
                }
                counts = held.keys.computeIfAbsent(key, k -> new Claims());
            }
            synchronized (counts) {
                if (counts.round != round) {
                    judge(held, key, counts);
                    counts.round = round;
                    counts.created = 0;
                    counts.removed = 0;
                }
                if (removed) {
                    counts.removed++;
                    if (counts.removed > counts.created + 1) {
                        Thread self = Thread.currentThread();
                        String name = self.getName();
                        counts.threads.add(name.isEmpty() ? "#" + self.threadId() : name);
                    }
                } else {
                    counts.created++;
                    counts.everCreated = true;
                }
            }
        } catch (RuntimeException | StackOverflowError unreadable) { // NOPMD AvoidCatchingGenericException - the key's own hashCode and equals run here
            // best effort: the map already answered the caller
        }
    }

    /**
     * Stops the count of #2033 on {@code map} for the rest of the run: a {@code compute},
     * {@code merge} or {@code putAll} may create an entry it does not count, and a removal of that
     * entry would read as one that had nothing to remove.
     *
     * @param map the map, by identity
     * @since 1.17.0
     */
    public void agentClaimsUntracked(Map<?, ?> map) {
        ClaimMap held = claims.get(IdentityKey.lookup(map));
        if (held == null) {
            register(map, true);
        } else if (!held.untracked) {
            held.untracked = true; // written once, not on every compute: the flag is shared by every thread
        }
    }

    /**
     * Starts following {@code map} and {@return its state, or {@code null} past the cap}. A map
     * ordered by its own comparator is not judged: it may hold one entry for keys this count tells
     * apart by {@code equals}, such as two spellings under {@code CASE_INSENSITIVE_ORDER}.
     */
    private @Nullable ClaimMap register(Map<?, ?> map, boolean untracked) {
        for (java.lang.ref.Reference<?> gone = collectedClaimMaps.poll(); gone != null; gone = collectedClaimMaps.poll()) {
            claims.remove(gone);
        }
        if (claims.size() >= MAX_CLAIM_MAPS) {
            return null;
        }
        boolean judged = !untracked
                && !(map instanceof java.util.SortedMap<?, ?> sorted && sorted.comparator() != null);
        ClaimMap fresh = judged ? new ClaimMap(unnamedLabels.ofType(map)) : UNTRACKED;
        ClaimMap held = claims.putIfAbsent(new IdentityKey.Weak(map, collectedClaimMaps), fresh);
        if (held == null) {
            return fresh;
        }
        if (untracked && !held.untracked) {
            held.untracked = true;
        }
        return held;
    }

    /**
     * Folds a key's last round into its map's finding, when its removals outnumbered what there
     * was and a counted call ever created the key. Under {@code counts}; takes {@code held} inside,
     * never the other way round. Runs no code of the key's: it is kept, and rendered in the report.
     */
    private static void judge(ClaimMap held, Object key, Claims counts) {
        if (counts.judgedRound == counts.round) {
            return;
        }
        counts.judgedRound = counts.round;
        int excess = counts.removed - counts.created - 1;
        if (excess <= 0 || !counts.everCreated) {
            counts.threads.clear();
            return;
        }
        synchronized (held) {
            held.rounds.set(Math.max(0, counts.round));
            if (excess > held.worstExcess) {
                held.worstExcess = excess;
                held.worstRemoved = counts.removed;
                held.worstCreated = counts.created;
            }
            if (held.shownKeys.size() < LostBuilds.KEYS_SHOWN && !held.shownKeys.contains(key)) {
                held.shownKeys.add(key);
            }
            held.threads.addAll(counts.threads);
        }
        counts.threads.clear();
    }

    /** One map's count for #2033: the keys followed, and the rounds whose removals outnumbered what there was. */
    private static final class ClaimMap {
        final String label;
        final Map<Object, Claims> keys = new ConcurrentHashMap<>();
        /** Set once a write the count cannot see touched the map; it is judged no more. */
        volatile boolean untracked;
        // Guarded by this.
        final java.util.BitSet rounds = new java.util.BitSet();
        int worstExcess;
        int worstRemoved;
        int worstCreated;
        /** The keys shown, kept as they are: rendered only in the report, outside every lock (#1704). */
        final List<Object> shownKeys = new ArrayList<>();
        final Set<String> threads = new java.util.TreeSet<>();

        ClaimMap(String label) {
            this.label = label;
            this.untracked = label.isEmpty();
        }
    }

    /** One key's creations and successful removals in its last round. Guarded by this. */
    private static final class Claims {
        int round = Integer.MIN_VALUE;
        int judgedRound = Integer.MIN_VALUE;
        int created;
        int removed;
        /** Whether a counted call created the key at any point in the run. */
        boolean everCreated;
        /** Threads whose removal went past what there was this round. */
        final Set<String> threads = new java.util.HashSet<>();
    }

    /** One finding per map whose successful removals of a key outnumbered its entries in some round (#2033). */
    private void addOverClaimedRemovals(Report r) {
        for (ClaimMap held : claims.values()) {
            if (held.untracked) {
                continue;
            }
            for (Map.Entry<Object, Claims> e : held.keys.entrySet()) {
                Claims counts = e.getValue();
                synchronized (counts) {
                    judge(held, e.getKey(), counts);
                }
            }
            int rounds;
            int removedMost;
            int createdThen;
            List<Object> keys;
            String threads;
            synchronized (held) {
                rounds = held.rounds.cardinality();
                removedMost = held.worstRemoved;
                createdThen = held.worstCreated;
                keys = List.copyOf(held.shownKeys);
                threads = String.join(", ", held.threads);
            }
            if (rounds == 0) {
                continue;
            }
            List<String> shown = new ArrayList<>(keys.size());
            for (Object key : keys) {
                shown.add(unnamedLabels.textOf(key));
            }
            String msg = String.format("Conditional removal on %s succeeded more often than there were entries to "
                            + "remove: in %d round(s), up to %d removal(s) of one key answered success after %d "
                            + "creation(s) of it, at most one entry being there when the round began (key%s %s; "
                            + "threads %s). Each successful removal needs an entry, so at least one caller was told "
                            + "it removed what another removed: a remove(key, value) or remove(key) that answers "
                            + "from a check made before the removal, rather than from the removal itself. A caller "
                            + "that takes true as a claim (a job, a lease, a slot) then acts twice. Return the "
                            + "removal's own result, or check and remove under one lock. Entries created by a call "
                            + "the agent does not count (unwoven code, a thread outside the run, a method of the "
                            + "map that is not put or putIfAbsent) read as missing creations" + SelfGuard.REPORT_NOTE + ".",
                    held.label, rounds, removedMost, createdThen,
                    shown.size() > 1 ? "s" : "", String.join(", ", shown), threads);
            r.violations.add(msg);
            r.structuredViolations.add(new Violation(
                    "NonAtomicConcurrentMapUpdate",
                    IssueSeverity.HIGH,
                    msg,
                    List.of(),
                    Map.of("issue", "overClaimedRemoval", "map", held.label, "rounds", rounds),
                    Instant.now()));
            // Seen, not inferred, for the map's counted calls: but an entry created by a call the
            // count does not see would make a correct removal read as one too many.
            r.grades.add(new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.PROMPT, msg,
                    DetectorTrust.Evidence.HEURISTIC));
        }
    }

    /**
     * Analyses what has been recorded about the observation and builds the report for it.
     *
     * @return the findings this detector collected during the run
     */
    public Report analyze() {
        Report r = new Report();
        for (Map.Entry<Site, State> entry : sites.entrySet()) {
            State s = entry.getValue();
            RoundState round = s.finding.get();
            if (round == null) continue;
            String checkedAt = checkSites.getOrDefault(entry.getKey().map(), "");
            FillGrade grade = round.fillGrade();
            boolean missOnly = grade != FillGrade.VERDICT;
            String msg = String.format(grade == FillGrade.EQUAL_VALUES
                    ? "Non-atomic '%s' on %s for key '%s' performed by %d threads (%s), each after "
                            + "it found the key absent and each putting an equal value — check-then-act "
                            + "on a ConcurrentMap is not atomic, so every caller filled the entry and "
                            + "the last put won. A cache filled from the key only computes it twice; a check "
                            + "that also decides other work, such as starting or registering something "
                            + "once, does that twice. Use computeIfAbsent, which builds the value once"
                            + SelfGuard.REPORT_NOTE + "."
                    : grade == FillGrade.OWN_INSTANCES
                    ? "Non-atomic '%s' on %s for key '%s' performed by %d threads (%s), each after "
                            + "it found the key absent and each putting its own new instance, with no change "
                            + "afterwards the detector could see (it reads a JDK collection's size, not an "
                            + "object's fields) — check-then-act on a ConcurrentMap is not atomic, so every "
                            + "caller filled the entry and the last put won. A cache of objects built from the "
                            + "key only builds one twice; a caller that goes on using the instance it put, such "
                            + "as a session or a registration, holds one the map dropped. Use computeIfAbsent, "
                            + "which builds the value once" + SelfGuard.REPORT_NOTE + "."
                    : "Non-atomic '%s' on %s for key '%s' performed by %d threads (%s) — "
                            + "check-then-act on a ConcurrentMap is not atomic; concurrent callers "
                            + "lose updates. Use putIfAbsent/computeIfAbsent/compute/merge"
                            + SelfGuard.REPORT_NOTE + ".",
                    s.operation,
                    s.mapLabel + s.firstUse
                            + (checkedAt.isEmpty() ? "" : " (checked at " + checkedAt + ")"),
                    s.key,
                    round.threadCount(),
                    String.join(", ", round.threadNames()));
            r.violations.add(msg);
            r.structuredViolations.add(new Violation(
                    "NonAtomicConcurrentMapUpdate",
                    IssueSeverity.HIGH,
                    msg,
                    List.of(),
                    Map.of(
                            "map", s.mapLabel,
                            "key", s.key,
                            "operation", s.operation,
                            "threadCount", round.threadCount()),
                    Instant.now()));
            // Two threads were seen racing on one key, under no lock they shared: the lost update.
            // When every pair was a woven fill on a miss putting an equal value, whether anything
            // was lost depends on what the check decided, which the agent cannot see: a prompt
            // (#1604). So are new instances with no equality of their own and no change the
            // detector saw afterwards, a cache of built objects (#1693). Values that differ by their
            // own equality, a value used after the put (a lock, an atomic, a future), or a JDK
            // collection whose size changed after its put lost an update: the verdict.
            r.grades.add(missOnly
                    ? new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.PROMPT, msg,
                            DetectorTrust.Evidence.HEURISTIC)
                    : new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.VERDICT, msg,
                            DetectorTrust.Evidence.CONTEXTUAL));
        }
        for (LostBuilds s : lostBuilds.values()) {
            List<String> keys = s.keys.stream().sorted().map(k -> "'" + k + "'").toList();
            String msg = String.format(
                    "'%s' on %s%s for key(s) %s%s: %d time(s) a thread found the key absent, built "
                            + "its own value and lost the putIfAbsent to another thread's (losers: %s), "
                            + "so each loser's value was built for nothing. If building it has side "
                            + "effects (a resource opened, a thread started, a @PostConstruct run), they "
                            + "ran once per loser too: build it once with computeIfAbsent. A cache of a "
                            + "cheap, pure value only builds it twice"
                            + SelfGuard.REPORT_NOTE + ".",
                    s.operation, s.mapLabel, s.firstUse, String.join(", ", keys),
                    s.count.get() > keys.size() && keys.size() == LostBuilds.KEYS_SHOWN ? " and others" : "",
                    s.count.get(), String.join(", ", s.threadNames));
            r.violations.add(msg);
            r.structuredViolations.add(new Violation(
                    "NonAtomicConcurrentMapUpdate",
                    IssueSeverity.MEDIUM,
                    msg,
                    List.of(),
                    Map.of(
                            "map", s.mapLabel,
                            "operation", s.operation,
                            "lostBuilds", s.count.get(),
                            "losingThreads", s.threadNames.size()),
                    Instant.now()));
            // Seen, not inferred; whether a loser's build mattered is not: a prompt, and MEDIUM, since
            // the common case is a cheap value built twice (#2008).
            r.grades.add(new GradedFindings.Grade(IssueSeverity.MEDIUM, TrustTier.PROMPT, msg,
                    DetectorTrust.Evidence.HEURISTIC));
        }
        for (KeylessState s : keyless.values()) {
            int overtaken = s.overtaken.get();
            if (overtaken == 0) continue;
            String msg = String.format(
                    "Non-atomic '%s' on %s: %d time(s) a thread checked the map, another thread "
                            + "wrote to it, then the first put as if its check still held (%s), with "
                            + "no lock held across the check and the put. A bounded map overfills "
                            + "and a one-time seed runs twice. Hold one lock across both, or keep the "
                            + "count in an AtomicInteger reserved with compareAndSet before the put"
                            + SelfGuard.REPORT_NOTE + ".",
                    s.operation, s.label, overtaken, String.join(", ", s.threadNames));
            r.violations.add(msg);
            r.structuredViolations.add(new Violation(
                    "NonAtomicConcurrentMapUpdate",
                    IssueSeverity.HIGH,
                    msg,
                    List.of(),
                    Map.of(
                            "map", s.label,
                            "operation", s.operation,
                            "threadCount", s.threadNames.size()),
                    Instant.now()));
            // Seen, not inferred, but whether the put depended on the check is not: a prompt.
            r.grades.add(new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.PROMPT, msg,
                    DetectorTrust.Evidence.HEURISTIC));
        }
        addLostMembers(r);
        addUncheckedLostMembers(r);
        addOverClaimedRemovals(r);
        staleWriteBacks.addTo(r);
        walks.addTo(r);
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    /**
     * {@return what removed the members of {@code site}, for its finding: the comparison (#1955),
     * the emptiness check before a removal of the same queue (#2115), or both}
     */
    private static String unlinkedBy(LostSite site) {
        String emptyCheck = "a remove(key, sameQueue) made after the removing thread found the collection empty "
                + "with isEmpty()";
        String comparison = "a conditional remove(key, value) that had compared the collection without it";
        if (site.compared && site.emptied) return comparison + ", or " + emptyCheck + ",";
        return site.emptied ? emptyCheck : comparison;
    }

    /** {@return the line naming one lost member} */
    private String lostLine(Object member, String adder, String remover) {
        return "'" + unnamedLabels.textOf(member) + "' added by thread '" + adder + "', unlinked by thread '"
                + remover + "'";
    }

    /** Counts one lost member at {@code at}, its entry made in {@code sites} on first use. */
    private LostSite countLost(Map<Site, LostSite> sites, Site at, String mapLabel, String line) {
        LostSite site = sites.computeIfAbsent(at, s -> new LostSite(mapLabel, unnamedLabels.textOf(s.key())));
        site.count.incrementAndGet();
        if (site.shown.size() < MAX_LOST_SHOWN) site.shown.add(line);
        return site;
    }

    /**
     * One finding per map and key that lost a member (#1955), the first lost members named. A member
     * a removal decided on an emptiness check left behind (#2115) is counted only while it is still
     * in the queue it was unlinked with: analysis runs after the run, so a drainer that rechecked the
     * queue it dropped has taken it out by then.
     */
    private void addLostMembers(Report r) {
        int dropped = heldDropped.get();
        Map<Site, LostSite> sites = new java.util.LinkedHashMap<>();
        for (Map.Entry<Site, LostSite> e : lostSites.entrySet()) {
            LostSite seen = e.getValue();
            LostSite site = new LostSite(seen.mapLabel, seen.key);
            site.count.set(seen.count.get());
            site.shown.addAll(seen.shown);
            site.compared = true;
            sites.put(e.getKey(), site);
        }
        for (Deferred left : deferred) {
            if (!holds(left.queue(), left.member(), false)) continue; // taken out after the removal: not lost
            countLost(sites, left.site(), left.mapLabel(), lostLine(left.member(), left.adder(), left.remover()))
                    .emptied = true;
        }
        for (LostSite site : sites.values()) {
            int lost = site.count.get();
            String msg = String.format("Collection held by %s under key '%s': %d member(s) lost (%s%s). Each "
                            + "adder read the same collection back from the map after adding to it, so it took "
                            + "the member as mapped, and %s then unlinked it with the member still in it: the map "
                            + "no longer holds it. A check of the collection then a removal of the entry is not "
                            + "atomic; drop the entry inside computeIfPresent, and add inside compute, so both "
                            + "run under the entry's lock%s"
                            + SelfGuard.REPORT_NOTE + ".",
                    site.mapLabel, site.key, lost, String.join(", ", site.shown),
                    lost > site.shown.size() ? " and others" : "", unlinkedBy(site),
                    dropped > 0 ? "; " + dropped + " collection(s) were not followed, past the "
                            + MAX_HELD_VALUES + " one run follows" : "");
            r.violations.add(msg);
            r.structuredViolations.add(new Violation(
                    "NonAtomicConcurrentMapUpdate",
                    IssueSeverity.HIGH,
                    msg,
                    List.of(),
                    Map.of("map", site.mapLabel, "key", site.key, "lostMembers", lost),
                    Instant.now()));
            // Seen, not inferred: the member is in a collection the map no longer holds, after its
            // adder read that collection back. Whether the program checks membership again is not
            // seen, so a prompt.
            r.grades.add(new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.PROMPT, msg,
                    DetectorTrust.Evidence.OBSERVED));
        }
    }

    /**
     * One finding per map and key that lost a member its adder never read back (#2101): the add
     * landed after the removal compared the collection, or after the removing thread found it empty
     * (#2115, counted only while the member is still in it), the collection left the map with it,
     * and its thread never added under the key again. Without a read-back nothing says the adder
     * took the member as mapped, so it ranks below a confirmed loss.
     */
    private void addUncheckedLostMembers(Report r) {
        Map<Site, LostSite> sites = new java.util.LinkedHashMap<>();
        for (Unchecked u : unchecked) {
            if (u.adderLastAdd().get() > u.addedAt()) continue; // added under the key again: it retried
            java.util.Collection<?> kept = u.kept();
            if (kept != null && !holds(kept, u.member(), false)) continue; // drained after the removal
            LostSite site = countLost(sites, u.site(), u.mapLabel(), lostLine(u.member(), u.adder(), u.remover()));
            if (kept != null) {
                site.emptied = true;
            } else {
                site.compared = true;
            }
        }
        int over = uncheckedCount.get() - MAX_UNCHECKED;
        for (LostSite site : sites.values()) {
            int lost = site.count.get();
            String msg = String.format("Collection held by %s under key '%s': %d member(s) lost unless rechecked "
                            + "(%s%s). Each was added after %s, and the collection then left the map with the "
                            + "member in it. Its adder never added under the key again, as a join that rechecks "
                            + "and retries would, so whether it took the member as mapped is not seen; if it did, "
                            + "the member is lost. A check of the collection then a removal of the "
                            + "entry is not atomic; drop the entry inside computeIfPresent, and add inside compute, "
                            + "so both run under the entry's lock%s" + SelfGuard.REPORT_NOTE + ".",
                    site.mapLabel, site.key, lost, String.join(", ", site.shown),
                    lost > site.shown.size() ? " and others" : "", checkedBy(site),
                    over > 0 ? "; " + over + " more were not kept, past the " + MAX_UNCHECKED + " one run keeps" : "");
            r.violations.add(msg);
            r.structuredViolations.add(new Violation(
                    "NonAtomicConcurrentMapUpdate",
                    IssueSeverity.MEDIUM,
                    msg,
                    List.of(),
                    Map.of("map", site.mapLabel, "key", site.key, "uncheckedLostMembers", lost),
                    Instant.now()));
            // The member is seen left in the unlinked collection, but no read says its adder cared
            // whether the entry stayed mapped: a medium prompt, below the confirmed loss.
            r.grades.add(new GradedFindings.Grade(IssueSeverity.MEDIUM, TrustTier.PROMPT, msg,
                    DetectorTrust.Evidence.HEURISTIC));
        }
    }

    /** {@return the check an unread member was added after, for its finding (#2101, #2115)} */
    private static String checkedBy(LostSite site) {
        String comparison = "a conditional remove(key, value) had compared the collection without it";
        String emptyCheck = "the removing thread found the collection empty with isEmpty(), before a "
                + "remove(key, sameQueue)";
        if (site.compared && site.emptied) return comparison + ", or " + emptyCheck;
        return site.emptied ? emptyCheck : comparison;
    }

    public static final class Report implements GradedFindings {
        /** Findings as human-readable lines, for the text report. */
        public final List<String> violations = new ArrayList<>();
        /** The same findings as {@link se.deversity.asynctest.report.Violation} objects, for machine-readable reports. */
        public final List<Violation> structuredViolations = new ArrayList<>();
        /** One grade per finding, in the order of {@link #violations}. */
        final List<GradedFindings.Grade> grades = new ArrayList<>();

        /**
         * {@return one grade per finding: a keyed pair is a {@code VERDICT}, unless every pair of
         * its round was a fill the agent saw after a check that found the key absent and every one
         * put an equal value, which is a {@code PROMPT} (#1604), or a new instance of a class with
         * no {@code equals} of its own that nothing changed afterwards, a {@code PROMPT} too
         * (#1693); a size or emptiness check then a
         * put is a {@code PROMPT} (#1249); a value built on a miss that lost its {@code putIfAbsent}
         * is a {@code MEDIUM} {@code PROMPT} (#2008); a member left in a collection another thread
         * unlinked is a {@code HIGH} {@code PROMPT} (#1955), one whose adder never read the key
         * again a {@code MEDIUM} {@code PROMPT} (#2101), removals of a key that answered success
         * more often than there were entries a {@code HIGH} {@code PROMPT} (#2033), and a value put
         * back over an invalidation a {@code MEDIUM} {@code PROMPT} (#1945), and an entry put in between
         * a walk of the map and the walker's {@code clear} a {@code MEDIUM} {@code PROMPT} (#2013)}
         *
         * @since 1.14.3
         */
        @Override
        public List<GradedFindings.Grade> grades() { return List.copyOf(grades); }

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() { return !violations.isEmpty(); }

        @Override
        public String toString() {
            if (violations.isEmpty()) return "NON-ATOMIC CONCURRENT MAP UPDATE — clean";
            StringBuilder sb = new StringBuilder("NON-ATOMIC CONCURRENT MAP UPDATE DETECTED:\n");
            for (String v : violations) sb.append("  - ").append(v).append('\n');
            sb.append("  Fix:\n")
              .append("    - Replace containsKey/get-then-put with computeIfAbsent, or putIfAbsent for a value cheap to build.\n")
              .append("    - Build a value with side effects once, with computeIfAbsent, not on every miss.\n")
              .append("    - Replace get-then-put read-modify-write with compute or merge.\n")
              .append("    - Hold one lock across a size or isEmpty check and the put it decides.\n")
              .append("    - Drop an entry whose value is a collection inside computeIfPresent, and add to it inside compute.\n")
              .append("    - Load a cached value inside computeIfAbsent, or drop it when a version taken before the load moved.\n")
              .append("    - These methods perform the whole compound operation atomically.\n");
            return sb.toString();
        }
    }
}
