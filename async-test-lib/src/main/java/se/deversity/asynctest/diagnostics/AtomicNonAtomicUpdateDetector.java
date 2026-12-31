package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.LongAdder;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

/**
 * Detects non-atomic compound updates on {@link AtomicInteger}, {@link AtomicLong},
 * {@link AtomicReference}, and similar: using {@code get()} then {@code set()} instead of
 * {@code compareAndSet()}, silently losing concurrent updates.
 *
 * <p>The Atomic* classes guarantee per-operation atomicity, but a {@code get}/{@code compute}/
 * {@code set} sequence is still a non-atomic read-modify-write that races with other threads.
 * The correct pattern is a CAS loop, or the built-in {@code updateAndGet}/{@code getAndUpdate}.
 *
 * <p>With the agent attached, a {@code get} followed by the same thread's {@code incrementAndGet},
 * {@code addAndGet} or another arithmetic update is a check-then-act too, {@code if (n.get() < LIMIT)
 * n.incrementAndGet()}, and is reported when another thread's update landed between the two
 * (#1249); see {@link #agentIncrement}.
 *
 * <p>With field weaving ({@code fields=true}) it also reports a state published too early (#1961):
 * a thread swaps an {@code AtomicReference} with {@code compareAndSet} and only then writes a
 * volatile field of the object that holds the reference, and another thread that already read the
 * new state reads that field before the write. Sentinel's circuit breaker did this with
 * {@code OPEN} and {@code nextRetryTimestamp}, so a reader saw an open breaker with the old retry
 * time and half-opened it at once. See {@link #agentPublished}.
 *
 * <p>Usage inside {@code @AsyncTest(includes = DetectorType.ATOMIC_NON_ATOMIC_UPDATE)}:
 * <pre>{@code
 * var mon = AsyncTestContext.atomicNonAtomicUpdateDetector();
 * int v = counter.get();
 * mon.recordGet(counter, "counter", Thread.currentThread());
 * counter.set(v + 1);   // BUG: concurrent updates from other threads are silently lost
 * mon.recordSet(counter, "counter", Thread.currentThread());
 * }</pre>
 */
public class AtomicNonAtomicUpdateDetector extends AbstractInstanceDetector<AtomicNonAtomicUpdateDetector.AtomicState> implements RoundScoped {

    /** The name under which {@link HappensBefore} knows the number of an atomic that is an object of its own. */
    private static final String ATOMIC_VALUE = "value";

    /** Stands for the atomic itself among the locks of a pair ({@link LockWords#isOwn}); no identity hash is negative. */
    private static final int OWN_NUMBER = -1;

    /** How many per-thread lines one atomic's woven findings keep; the count stays exact. */
    private static final int MAX_WOVEN_DETAILS = 8;

    static final class AtomicState extends SelfGuard.TrackedInstance {
        final String name;
        final Map<Long, Integer> pendingGetByThread = new ConcurrentHashMap<>();
        final AtomicInteger      nonAtomicUpdates   = new AtomicInteger();
        /** Read-then-store pairs the agent saw two threads of a round make (#1157). */
        final AtomicInteger      wovenUpdates       = new AtomicInteger();
        final List<String>       details            = new CopyOnWriteArrayList<>();
        /** Per thread, its last read then store through woven calls in the round in progress (#1157). */
        final Map<Long, PairStore> roundPairs       = new ConcurrentHashMap<>();
        /** Per thread, which of the others' pairs it came after in the round in progress (#2300). */
        final Map<Long, KnownPairs> knownPairs      = new ConcurrentHashMap<>();
        /** Per thread, its last woven read that no store or update has spent yet. */
        final Map<Long, WovenRead> wovenReads       = new ConcurrentHashMap<>();
        /** Woven stores and updates of this atomic, so a read can tell one landed after it (#1249). */
        final AtomicInteger      writes             = new AtomicInteger();
        /** Reads another thread's update overtook before this thread's own update (#1249). */
        final AtomicInteger      checkThenUpdates   = new AtomicInteger();
        /** Where the stores behind {@link #wovenUpdates} were made (#1727). */
        final AccessSites        storeSites         = new AccessSites();
        /** Where the updates behind {@link #checkThenUpdates} were made (#1727). */
        final AccessSites        updateSites        = new AccessSites();
        /** The locks every read-then-store pair of this round held throughout; null before one. */
        final AtomicReference<int @Nullable []> roundPairLocks = new AtomicReference<>();

        /** The last successful woven compareAndSet of this slot, or null (#1961). */
        volatile @Nullable Published lastPublished;

        /** The round that last left something to clear here; see {@link #roundInProgress()} (#1658). */
        volatile int usedIn;

        AtomicState(String name) { this.name = name; }
    }

    /** A woven read: the locks held at it, and how many woven writes the atomic had seen. */
    // A carrier, never compared or hashed.
    @SuppressWarnings("ArrayRecordComponent")
    record WovenRead(int[] locks, int writesSeen) { }

    // ---- #2300: pairs of which one was over before the other began ----

    /** The store that ended a pair: which of the atomic's woven writes it was, and its thread's clock at it. */
    record PairStore(int write, HappensBefore.Stamp stamp) { }

    /** What one thread knows of the others' pairs in the round in progress; used by that thread only. */
    static final class KnownPairs {
        /** The atomic's woven writes when this thread last asked. */
        int asked;
        /** Per other thread, the {@link PairStore#write} of its last pair that this thread came after. */
        final Map<Long, Integer> cameAfter = new ConcurrentHashMap<>();
    }

    /**
     * Notes which of the other threads' pairs the calling thread comes after. Called before each of
     * its operations that reads the atomic, and each pair is asked about once, at the first such
     * operation after it. That is what tells the order the program made, by a future it waited for
     * or a lock, from the one the atomic gives to whoever reads its value: two workers that race on
     * {@code if (n.get() < 10) n.set(n.get() + 1)} are ordered by the atomic itself whenever they
     * happen not to overlap, and the check is where the second one learns of the first.
     */
    private static void askWhatCameBefore(AtomicState s, long thread) {
        if (s.roundPairs.isEmpty()) {
            return;
        }
        // Before the pairs: one that is missing below is then asked about next time, or never excused.
        int writes = s.writes.get();
        KnownPairs known = s.knownPairs.computeIfAbsent(thread, id -> new KnownPairs());
        if (known.asked == writes) {
            return;
        }
        HappensBefore.Stamp now = HappensBefore.current();
        for (Map.Entry<Long, PairStore> other : s.roundPairs.entrySet()) {
            PairStore pair = other.getValue();
            if (pair.write() > known.asked
                    && HappensBefore.ordered(other.getKey(), pair.stamp(), thread, now)) {
                known.cameAfter.put(other.getKey(), pair.write());
            }
        }
        known.asked = writes;
    }

    /** {@return whether another thread has made a pair that {@code thread} had not come after when it last read} */
    private static boolean overlapsAPair(AtomicState s, long thread) {
        KnownPairs known = s.knownPairs.get(thread);
        for (Map.Entry<Long, PairStore> other : s.roundPairs.entrySet()) {
            if (other.getKey() == thread) {
                continue;
            }
            Integer cameAfter = known == null ? null : known.cameAfter.get(other.getKey());
            if (cameAfter == null || cameAfter != other.getValue().write()) {
                return true;
            }
        }
        return false;
    }

    // ---- #1961: a state published by compareAndSet before the field its readers need ----

    /** How many first reads of a field inside a publication window one round keeps. */
    static final int MAX_PUBLICATION_READS = 4096;
    /** How many first writes of a field after a publication one round keeps. */
    static final int MAX_PUBLICATION_WRITES = 4096;
    /** How many writes after its swap one publisher's window counts. */
    static final int MAX_WRITES_PER_WINDOW = 8;

    /** A successful compareAndSet: its order, who made it, and what it stored. */
    record Published(long id, long threadId, String threadName, int valueIdentity, String valueLabel) { }

    /** Which publication a field access belongs to, and the field. */
    record PublicationKey(long publishedId, IdentityKey owner, String field) { }

    /** One reader's first read of a field after one publication. */
    record ReaderKey(long readerId, PublicationKey key) { }

    /** A reader's first read of a field after it saw a publication, ordered by {@link #publicationOrder}. */
    record PublicationRead(PublicationKey key, long order, String readerName, Published published,
                           String slotName) { }

    /**
     * What this thread's next volatile field accesses are judged against: the last publication it
     * made ({@code publisher}) or saw. It holds the detector, the slot and the owner it last judged
     * weakly, so a helper thread that outlives its run pins none of them.
     */
    static final class PublicationWindow {
        final WeakReference<AtomicNonAtomicUpdateDetector> detector;
        final WeakReference<Object> slot;
        final String stateName;
        final Published published;
        final boolean publisher;
        final int round;
        /** Writes this publisher's window has counted. */
        int writes;
        @Nullable WeakReference<Object> judgedOwner;
        boolean judgedHolds;
        @Nullable String slotField;
        /** The last field read in this window, of {@link #judgedOwner}, so a repeated read costs nothing. */
        @Nullable String lastReadField;

        PublicationWindow(AtomicNonAtomicUpdateDetector detector, Object slot, String stateName,
                          Published published, boolean publisher, int round) {
            this.detector = new WeakReference<>(detector);
            this.slot = new WeakReference<>(slot);
            this.stateName = stateName;
            this.published = published;
            this.publisher = publisher;
            this.round = round;
        }
    }

    private static final ThreadLocal<@Nullable PublicationWindow> WINDOW = new ThreadLocal<>();

    /**
     * Set once a woven field instruction ran, which only {@code fields=true} weaves: until then no
     * window opens, so a run without field weaving allocates nothing per swap. The swap's own read of
     * the field holding the reference sets it before the swap.
     */
    private static volatile boolean fieldsWoven;

    /**
     * Called by the hook of every woven field instruction: field weaving is on, so the volatile
     * field hooks this detector's publication windows depend on are woven too (#1961).
     *
     * @since 1.15.2
     */
    public static void fieldsWoven() {
        if (!fieldsWoven) {
            fieldsWoven = true;
        }
    }

    /**
     * Set once any thread opened a window, so a volatile access in a JVM where no woven
     * compareAndSet ever succeeded costs one volatile read.
     */
    private static volatile boolean windowsOpened;

    /**
     * The {@code AtomicReference} instance fields of a class and its superclasses that the library
     * could open, and whether one could not be (a module that does not open its package, #2100).
     */
    private static final class ReferenceFields {
        private final Field[] readable;
        /** The class declaring the first field that could not be opened, or {@code null}: the package to open. */
        private final @Nullable String closedIn;

        ReferenceFields(Field[] readable, @Nullable String closedIn) {
            this.readable = readable;
            this.closedIn = closedIn;
        }
    }

    /** {@link ReferenceFields} per class, the readable ones made accessible. */
    private static final ClassValue<ReferenceFields> REFERENCE_FIELDS = new ClassValue<>() {
        @Override
        protected ReferenceFields computeValue(Class<?> type) {
            List<Field> found = new ArrayList<>();
            String closedIn = null;
            for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers()) && AtomicReference.class.isAssignableFrom(f.getType())) {
                        if (f.trySetAccessible()) {
                            found.add(f);
                        } else if (closedIn == null) {
                            closedIn = c.getName();
                        }
                    }
                }
            }
            return new ReferenceFields(found.toArray(new Field[0]), closedIn);
        }
    };

    /** The class declaring an {@code AtomicReference} field of a holder that could not be read; any one will do (#2100). */
    private volatile @Nullable String unreadableHolder;

    /**
     * {@return the name of the class declaring an {@code AtomicReference} field the library could not
     * open, of an object written or read inside a publication window that no readable field showed
     * to hold the published slot, or {@code null} when there was none} Such an object may hold the
     * slot unseen, so its fields are not judged; the declaring class names the package to open
     * (#2100).
     *
     * @since 1.17.0
     */
    public @Nullable String unreadableHolder() {
        return unreadableHolder;
    }

    /** Orders publications, writes and reads; a read before a write has the smaller number. */
    private final AtomicLong publicationOrder = new AtomicLong();
    /** The round each window belongs to; bumped at each round start and at analysis. */
    private final AtomicInteger round = new AtomicInteger();
    /** The publisher's first write of each field after its publication, this round. */
    private final Map<PublicationKey, Long> publishedWrites = new ConcurrentHashMap<>();
    /** Publications whose writes prepared the publisher's next store instead (#1961 review). */
    private final Set<Long> withdrawn = ConcurrentHashMap.newKeySet();
    /** Each reader's first read of each field after a publication it saw, this round. */
    private final Map<ReaderKey, Boolean> readSeen = new ConcurrentHashMap<>();
    private final Queue<PublicationRead> publicationReads = new ConcurrentLinkedQueue<>();
    private final AtomicInteger publicationReadCount = new AtomicInteger();
    private final AtomicInteger publicationWriteCount = new AtomicInteger();
    private final LongAdder droppedPublicationAccesses = new LongAdder();
    /** Judged rounds: per slot and field, how many early reads, and the first. */
    private final Map<String, Integer> earlyCounts = java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>());
    private final Map<String, PublicationRead> earlyFirst = new ConcurrentHashMap<>();

    @Override
    AtomicState newState(Object instance, String label) {
        return new AtomicState(label);
    }

    /**
     * Call after {@code atomic.get()}.
     *
     * @param atomic the atomic being recorded, tracked by identity
     * @param name a label identifying the atomic in the report
     * @param thread the thread performing the operation
     */
    public void recordGet(Object atomic, String name, Thread thread) {
        if (atomic == null || thread == null) return;
        AtomicState s = stateFor(atomic, name, "Atomic");
        s.noteAccess(atomic, false);
        s.pendingGetByThread.put(thread.threadId(), 1);
        used(s);
    }

    /**
     * Call after {@code atomic.set()} (a non-CAS write).
     * If the same thread previously called {@link #recordGet} without an intervening CAS,
     * the sequence is flagged as a lost-update race.
     *
     * @param atomic the atomic being recorded, tracked by identity
     * @param name a label identifying the atomic in the report
     * @param thread the thread performing the operation
     */
    public void recordSet(Object atomic, String name, Thread thread) {
        if (atomic == null || thread == null) return;
        AtomicState s = stateFor(atomic, name, "Atomic");
        s.noteAccess(atomic, true);
        Integer pending = s.pendingGetByThread.remove(thread.threadId());
        if (pending != null) {
            s.nonAtomicUpdates.incrementAndGet();
            s.details.add(String.format(
                "Thread '%s' read %s then set it without compareAndSet — update is lost under concurrency",
                thread.getName(), s.name));
        }
    }

    /**
     * Call after a successful {@code atomic.compareAndSet()} — clears the pending-get flag.
     *
     * @param atomic the atomic being recorded, tracked by identity
     * @param name a label identifying the atomic in the report
     * @param thread the thread performing the operation
     */
    public void recordCas(Object atomic, String name, Thread thread) {
        if (atomic == null || thread == null) return;
        stateFor(atomic, name, "Atomic").pendingGetByThread.remove(thread.threadId());
    }

    /**
     * Records a read the agent saw at a call site (#1157).
     *
     * @param atomic the atomic the call site read, tracked by identity
     * @since 1.14.1
     */
    public void agentRead(Object atomic) {
        agentRead(atomic, null, atomic);
    }

    /**
     * {@link #agentRead(Object)} for a slot that is not an object of its own: a field reached
     * through an updater, tracked by {@code key} and named {@code name}, whose receiver's monitor
     * is the one that can guard it (#1275).
     *
     * @param key      the object the slot is tracked by
     * @param name     the slot's name in a finding; {@code null} names it after {@code key}
     * @param receiver the object whose field the slot is
     * @since 1.14.4
     */
    public void agentRead(Object key, @Nullable String name, Object receiver) {
        if (key == null) return;
        AtomicState s = stateFor(key, name, "Atomic");
        s.noteAccess(receiver, false);
        long thread = Thread.currentThread().threadId();
        askWhatCameBefore(s, thread);
        s.wovenReads.put(thread, new WovenRead(HeldLocks.intersect(null, receiver, true), s.writes.get()));
        used(s);
    }

    /**
     * Records a plain store the agent saw at a call site (#1157). Unlike {@link #recordSet}, where
     * the test says it wrote a compound update, this sees every store in the code under test, so
     * two things that are correct must stay silent. A single writer doing {@code set(get() + 1)}
     * while others read loses nothing, so a read then store counts only once a second thread of the
     * round has done the same. And a lock-free read elsewhere says nothing about an update made
     * under a lock, which is how Spring's {@code ConcurrentReferenceHashMap} and Jackson's
     * {@code PrivateMaxEntriesMap} keep their counts: so each pair is judged by the locks it held
     * from its read to its store, not by every access the atomic ever saw. Nor does a pair that was
     * over before this one's read lose anything, as in tasks of which each is waited for before the
     * next is submitted, unless it is only the atomic that says so (#2300); see
     * {@link #askWhatCameBefore}. Nor does the owner of a hand-written reentrant lock, that counts in
     * the number it took by a swap of its 0 for a 1: until it stores a 0, only it stores there (#2292).
     *
     * @param atomic the atomic the call site wrote, tracked by identity
     * @since 1.14.1
     */
    public void agentStore(Object atomic) {
        agentStore(atomic, null, atomic);
    }

    /**
     * {@link #agentStore(Object)} for a slot tracked by {@code key}, as
     * {@link #agentRead(Object, String, Object)} describes (#1275).
     *
     * @param key      the object the slot is tracked by
     * @param name     the slot's name in a finding; {@code null} names it after {@code key}
     * @param receiver the object whose field the slot is
     * @since 1.14.4
     */
    public void agentStore(Object key, @Nullable String name, Object receiver) {
        if (key == null) return;
        AtomicState s = stateFor(key, name, "Atomic");
        s.noteAccess(receiver, true);
        int write = s.writes.incrementAndGet();
        Thread thread = Thread.currentThread();
        WovenRead atRead = s.wovenReads.remove(thread.threadId());
        if (atRead == null) {
            return;
        }
        int[] heldThroughout = heldSince(atRead, name, receiver);
        int[] commonToPairs = s.roundPairLocks.updateAndGet(common -> common == null
                ? heldThroughout : Lockset.intersect(common, heldThroughout));
        // Put before the others are looked at, so of two that store at once at least one sees the other.
        boolean firstThisRound = s.roundPairs.put(thread.threadId(),
                new PairStore(write, HappensBefore.current())) == null;
        used(s);
        if (commonToPairs.length > 0 || !overlapsAPair(s, thread.threadId())) {
            return;
        }
        s.wovenUpdates.incrementAndGet();
        s.storeSites.note(true, "set");
        if (firstThisRound && s.details.size() < MAX_WOVEN_DETAILS) {
            s.details.add(String.format(
                "Thread '%s' read %s then set it, as another thread did in the same round, "
                    + "without compareAndSet", thread.getName(), s.name));
        }
    }

    /** {@return the locks held since {@code read} and now, and the number itself for the thread whose own it is (#2292)} */
    private static int[] heldSince(WovenRead read, @Nullable String name, Object receiver) {
        int[] held = HeldLocks.intersect(read.locks(), receiver, true);
        if (!LockWords.isOwn(receiver, name == null ? ATOMIC_VALUE : name)) {
            return held;
        }
        int[] withTheNumber = Arrays.copyOf(held, held.length + 1);
        withTheNumber[held.length] = OWN_NUMBER;
        return withTheNumber;
    }

    /**
     * Records a store to an {@code AtomicReference} the agent saw (#1174). An enum, a
     * {@code Boolean} or {@code null} is a status rather than something built from the read, which is
     * what Jackson's {@code drainStatus} is, so it ends the read as a swap does. Anything else is
     * judged as {@link #agentStore} judges a number.
     *
     * @param reference the reference the call site wrote, tracked by identity
     * @param stored    what it stored
     * @since 1.14.1
     */
    public void agentReferenceStore(Object reference, @Nullable Object stored) {
        agentReplaced(reference);
        if (stored == null || stored instanceof Enum<?> || stored instanceof Boolean) {
            agentSwap(reference);
        } else {
            agentStore(reference);
        }
    }

    /**
     * Records an atomic update the agent saw at a call site, which ends a pending read (#1157).
     *
     * @param atomic the atomic the call site updated, tracked by identity
     * @since 1.14.1
     */
    public void agentSwap(Object atomic) {
        agentSwap(atomic, null);
    }

    /**
     * {@link #agentSwap(Object)} for a slot tracked by {@code key} (#1275).
     *
     * @param key  the object the slot is tracked by
     * @param name the slot's name in a finding; {@code null} names it after {@code key}
     * @since 1.14.4
     */
    public void agentSwap(Object key, @Nullable String name) {
        if (key == null) return;
        endWindowOn(key);
        AtomicState s = stateFor(key, name, "Atomic");
        long thread = Thread.currentThread().threadId();
        askWhatCameBefore(s, thread);
        s.writes.incrementAndGet();
        s.wovenReads.remove(thread);
    }

    /**
     * Records an atomic arithmetic update the agent saw at a call site ({@code incrementAndGet},
     * {@code getAndIncrement}, the decrements, {@code addAndGet}, {@code getAndAdd}), and reports a
     * check-then-act (#1249). Alone it is one atomic update. After this thread's own read with no
     * update of its own between, it is the act half of {@code if (n.get() < LIMIT)
     * n.incrementAndGet()}, which the update cannot make atomic: so it is reported when another
     * thread's update of the atomic landed between the read and this one, which is the interleaving
     * that over-admits, and when no lock was held from the read through this update. The agent
     * cannot see values, so it judges the update's method instead: an update in a method where no
     * branch tests an atomic read is woven as a swap and never reaches here (#1611), and any other
     * update matches the read even when the code ignored it.
     *
     * @param atomic the atomic the call site updated, tracked by identity
     * @since 1.14.3
     */
    public void agentIncrement(Object atomic) {
        agentIncrement(atomic, null, atomic);
    }

    /**
     * {@link #agentIncrement(Object)} for a slot tracked by {@code key}, as
     * {@link #agentRead(Object, String, Object)} describes (#1275).
     *
     * @param key      the object the slot is tracked by
     * @param name     the slot's name in a finding; {@code null} names it after {@code key}
     * @param receiver the object whose field the slot is
     * @since 1.14.4
     */
    public void agentIncrement(Object key, @Nullable String name, Object receiver) {
        if (key == null) return;
        AtomicState s = stateFor(key, name, "Atomic");
        s.noteAccess(receiver, true);
        Thread thread = Thread.currentThread();
        askWhatCameBefore(s, thread.threadId());
        WovenRead read = s.wovenReads.remove(thread.threadId());
        int writesBefore = s.writes.getAndIncrement();
        if (read == null || writesBefore == read.writesSeen()
                || HeldLocks.intersect(read.locks(), receiver, true).length > 0) {
            return;
        }
        s.checkThenUpdates.incrementAndGet();
        s.updateSites.note(true, "update");
        if (s.details.size() < MAX_WOVEN_DETAILS) {
            s.details.add(String.format(
                "Thread '%s' read %s, another thread updated it, then the first updated it as if "
                    + "its read still held", thread.getName(), s.name));
        }
    }

    /**
     * Records a successful woven {@code compareAndSet} of an {@code AtomicReference} (#1961). The
     * thread's first volatile writes to fields of an object that holds {@code slot} after it, up to
     * {@link #MAX_WRITES_PER_WINDOW}, are the rest of the transition the swap published, and a
     * reader that saw {@code value} and read such a field before the write read the old value with
     * the new state. The order is exact: the read is numbered after it returned and the write before
     * it stored, so a read numbered first returned the field's earlier value. The window ends at the
     * thread's next operation on {@code slot}; a store or swap there means the writes since prepared
     * that next store, as in {@code next = t; state.compareAndSet(..)} run twice, so they are
     * withdrawn, while a read keeps them.
     *
     * @param slot  the reference the call site swapped
     * @param value what the swap stored
     * @since 1.15.2
     */
    public void agentPublished(Object slot, @Nullable Object value) {
        if (slot == null || !fieldsWoven) return;
        AtomicState s = stateFor(slot, null, "Atomic");
        Thread thread = Thread.currentThread();
        Published published = new Published(publicationOrder.incrementAndGet(), thread.threadId(),
                thread.getName(), System.identityHashCode(value), label(value));
        s.lastPublished = published;
        used(s);
        open(new PublicationWindow(this, slot, s.name, published, true, round.get()));
    }

    /**
     * Records a woven read of an {@code AtomicReference} that returned {@code value} (#1961): when
     * another thread's last successful swap stored it, this thread's following volatile reads of
     * fields of objects holding the slot are judged against that thread's writes. A publisher's read
     * of its own slot ends its window and keeps its writes.
     *
     * @param slot  the reference the call site read
     * @param value what the read returned
     * @since 1.15.2
     */
    public void agentObserved(Object slot, @Nullable Object value) {
        if (slot == null || !windowsOpened) return;
        AtomicState s = stateFor(slot, null, "Atomic");
        Published published = s.lastPublished;
        PublicationWindow open = WINDOW.get();
        if (open != null && same(open.slot.get(), slot)) {
            if (!open.publisher && published != null && same(open.published, published)) {
                return; // the same publication read again
            }
            WINDOW.remove();
        }
        if (published == null || published.valueIdentity() != System.identityHashCode(value)
                || published.threadId() == Thread.currentThread().threadId()) {
            return;
        }
        open(new PublicationWindow(this, slot, s.name, published, false, round.get()));
    }

    /**
     * A woven store or update of {@code slot} that is not a publication (#1961 review): a
     * {@code set}, {@code getAndSet} or an update form replaced the value, so a reader of it did not
     * see the last compareAndSet, and the thread's window on the slot ends.
     *
     * @param slot the reference the call site stored into
     * @since 1.15.2
     */
    public void agentReplaced(Object slot) {
        if (slot == null || !windowsOpened) return;
        stateFor(slot, null, "Atomic").lastPublished = null;
        endWindowOn(slot);
    }

    /** Makes {@code window} this thread's. */
    private static void open(PublicationWindow window) {
        WINDOW.set(window);
        windowsOpened = true;
    }

    /**
     * Ends this thread's window on {@code slot} at a store or swap of it; a publisher's writes since
     * its swap prepared this one, so they are withdrawn.
     */
    private static void endWindowOn(Object slot) {
        if (!windowsOpened) return;
        PublicationWindow open = WINDOW.get();
        if (open != null && same(open.slot.get(), slot)) {
            WINDOW.remove();
            AtomicNonAtomicUpdateDetector d = open.detector.get();
            if (open.publisher && d != null) {
                d.withdrawn.add(open.published.id());
            }
        }
    }

    /** This thread's window if its detector is alive and in the same round; a dead one is dropped. */
    private static @Nullable PublicationWindow liveWindow() {
        PublicationWindow window = WINDOW.get();
        if (window == null) return null;
        AtomicNonAtomicUpdateDetector d = window.detector.get();
        if (d == null || window.round != d.round.get()) {
            WINDOW.remove();
            return null;
        }
        return window;
    }

    /**
     * A woven volatile field write (#1961): inside this thread's own publication window, the first
     * write of each field of an object that holds the published slot.
     *
     * @param owner the object whose field was written; a class (a static field) is ignored
     * @param field the field's {@code declaringClass.field} identifier
     * @since 1.15.2
     */
    public static void volatileWritten(@Nullable Object owner, String field) {
        if (!windowsOpened) return;
        PublicationWindow window = liveWindow();
        if (owner == null || window == null || !window.publisher || window.writes >= MAX_WRITES_PER_WINDOW
                || !holdsSlot(window, owner)) {
            return;
        }
        AtomicNonAtomicUpdateDetector d = window.detector.get();
        if (d == null) return;
        long order = d.publicationOrder.incrementAndGet(); // before the store
        window.writes++;
        if (d.publicationWriteCount.get() >= MAX_PUBLICATION_WRITES) {
            d.droppedPublicationAccesses.increment();
            return;
        }
        PublicationKey key = new PublicationKey(window.published.id(), new IdentityKey(owner), field);
        if (d.publishedWrites.putIfAbsent(key, order) == null) {
            d.publicationWriteCount.incrementAndGet();
        }
    }

    /**
     * A woven volatile field read (#1961): inside a window this thread opened by reading another
     * thread's publication, the first read of each field of an object that holds the slot.
     *
     * @param owner the object whose field was read; a class (a static field) is ignored
     * @param field the field's {@code declaringClass.field} identifier
     * @since 1.15.2
     */
    public static void volatileRead(@Nullable Object owner, String field) {
        if (!windowsOpened) return;
        PublicationWindow window = liveWindow();
        if (window == null || window.publisher || owner == null) return;
        WeakReference<Object> judged = window.judgedOwner;
        if (same(field, window.lastReadField) && judged != null && same(judged.get(), owner)) return;
        AtomicNonAtomicUpdateDetector d = window.detector.get();
        if (d == null) return;
        long order = d.publicationOrder.incrementAndGet(); // after the read returned
        boolean holds = holdsSlot(window, owner); // judges owner, so the memo above compares it
        window.lastReadField = field;
        if (!holds) return;
        if (d.publicationReadCount.get() >= MAX_PUBLICATION_READS) {
            d.droppedPublicationAccesses.increment();
            return;
        }
        Thread thread = Thread.currentThread();
        PublicationKey key = new PublicationKey(window.published.id(), new IdentityKey(owner), field);
        if (d.readSeen.putIfAbsent(new ReaderKey(thread.threadId(), key), Boolean.TRUE) != null) return;
        d.publicationReadCount.incrementAndGet();
        d.publicationReads.add(new PublicationRead(key, order, thread.getName(), window.published,
                window.slotField == null ? window.stateName : window.slotField));
    }

    /**
     * Whether {@code owner} is an object one of whose {@code AtomicReference} fields, its own or
     * inherited, is the window's slot. A field the library cannot open (a module that does not
     * open its package) is not read, so such an owner is not known to hold the slot; its class is
     * kept for {@link #unreadableHolder}, which the runner names once per test.
     */
    private static boolean holdsSlot(PublicationWindow window, @Nullable Object owner) {
        if (owner == null || owner instanceof Class<?>) return false;
        WeakReference<Object> judged = window.judgedOwner;
        if (judged != null && same(judged.get(), owner)) return window.judgedHolds;
        Object slot = window.slot.get();
        window.judgedOwner = new WeakReference<>(owner);
        window.judgedHolds = false;
        if (slot == null) return false;
        ReferenceFields fields = REFERENCE_FIELDS.get(owner.getClass());
        for (Field f : fields.readable) {
            try {
                if (same(f.get(owner), slot)) {
                    window.slotField = f.getDeclaringClass().getSimpleName() + "." + f.getName();
                    window.judgedHolds = true;
                    return true;
                }
            } catch (IllegalAccessException | RuntimeException e) { // NOPMD - unreadable: not known to hold the slot
                // unreadable: not known to hold the slot, so the next field is tried
            }
        }
        if (fields.closedIn != null) {
            AtomicNonAtomicUpdateDetector d = window.detector.get();
            if (d != null && d.unreadableHolder == null) {
                d.unreadableHolder = fields.closedIn; // the package to open; said once per test by the runner (#2100)
            }
        }
        return false;
    }

    /** Identity, which is what a slot and its holder are matched by. */
    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"})
    private static boolean same(@Nullable Object a, @Nullable Object b) {
        return a == b;
    }

    /** An enum's name or a {@code Boolean}; anything else by its class, so no user code runs here. */
    private static String label(@Nullable Object value) {
        if (value == null) return "null";
        if (value instanceof Enum<?> e) return e.name();
        if (value instanceof Boolean b) return b.toString();
        return value.getClass().getSimpleName();
    }

    /**
     * Judges the round's reads against its writes and forgets both (#1961 review): a window ends
     * with its round, so nothing a later round records can match them.
     */
    private void judgePublications() {
        for (PublicationRead read : publicationReads) {
            if (withdrawn.contains(read.key().publishedId())) continue;
            Long written = publishedWrites.get(read.key());
            if (written == null || read.order() > written) continue;
            String where = read.slotName() + " -> " + read.key().field();
            earlyCounts.merge(where, 1, Integer::sum);
            earlyFirst.putIfAbsent(where, read);
        }
        publicationReads.clear();
        publishedWrites.clear();
        readSeen.clear();
        withdrawn.clear();
        publicationReadCount.set(0);
        publicationWriteCount.set(0);
        round.incrementAndGet();
    }

    /**
     * Closes the round in progress: a get left pending on a pool thread must not pair with a
     * set that the same thread makes in the next round, which the runner orders after it.
     *
     * @since 1.11.2
     */
    @Override
    public void markInvocationStart() {
        closeRound(s -> {
            s.pendingGetByThread.clear();
            s.wovenReads.clear();
            s.roundPairs.clear();
            s.knownPairs.clear();
            s.roundPairLocks.set(null);
            s.lastPublished = null;
        });
        judgePublications();
    }

    /** Has the next round start clear {@code s}; called once the use is in it. */
    private void used(AtomicState s) {
        int round = roundInProgress();
        if (s.usedIn != round) {
            s.usedIn = round;
            usedThisRound(s);
        }
    }

    /**
     * {@return report of non-atomic compound updates}
     */
    public AtomicNonAtomicUpdateReport analyze() {
        AtomicNonAtomicUpdateReport r = new AtomicNonAtomicUpdateReport();
        for (AtomicState s : states()) {
            // A get+set pair inside a critical section every access of its round shares is
            // excluded from the interleaving this detector names, so the lockset decides, as for
            // the Shared* family. Judged per round: the runner orders rounds, so a different lock
            // in each round loses no update. A single thread's get+set still counts, as it always
            // has: the pattern is the finding, and the next thread only has to arrive.
            if (s.nonAtomicUpdates.get() > 0 && s.sawUnguardedRound()) {
                String finding = String.format("%s: %d non-atomic get+set sequence(s) detected" + SelfGuard.REPORT_NOTE,
                    s.name, s.nonAtomicUpdates.get());
                r.add(finding, new AccessSites()); // the test's own record call is the place
                r.grades.add(new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.VERDICT, finding,
                        DetectorTrust.Evidence.CONTEXTUAL));
                r.details.addAll(s.details);
            }
            // The agent sees calls and not values, so it cannot tell set(get() + 1) from a thread
            // that reads and then stores something unrelated. That is a prompt to look, not a
            // verdict: the test's own record call is what says an update was compound.
            if (s.wovenUpdates.get() > 0 && s.sawUnguardedRound()) {
                String finding = String.format("%s: %d get+set sequence(s) from two threads of a round, "
                    + "with no lock held across both" + SelfGuard.REPORT_NOTE,
                    s.name, s.wovenUpdates.get());
                r.add(finding, s.storeSites);
                r.grades.add(new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.PROMPT, finding,
                        DetectorTrust.Evidence.HEURISTIC));
                r.details.addAll(s.details);
            }
            // A check, another thread's update, then this thread's update (#1249): seen, not
            // inferred, but whether the update depended on the check is not, so a prompt.
            if (s.checkThenUpdates.get() > 0 && s.sawUnguardedRound()) {
                String finding = String.format("%s: %d check-then-update sequence(s): a thread read it, "
                    + "another thread updated it, then the first updated it with no lock held across "
                    + "its read and update" + SelfGuard.REPORT_NOTE, s.name, s.checkThenUpdates.get());
                r.add(finding, s.updateSites);
                r.grades.add(new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.PROMPT, finding,
                        DetectorTrust.Evidence.HEURISTIC));
                if (s.wovenUpdates.get() == 0) {
                    r.details.addAll(s.details);
                }
            }
        }
        judgePublications();
        addEarlyPublications(r);
        return DetectorFailurePolicy.checkedReport(this, r);
    }

    /**
     * Reports each field read with a state its publisher had not finished (#1961): one finding per
     * slot and field, the first reader and publisher named.
     */
    private void addEarlyPublications(AtomicNonAtomicUpdateReport r) {
        Map<String, Integer> counts;
        synchronized (earlyCounts) {
            counts = new java.util.LinkedHashMap<>(earlyCounts);
        }
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            PublicationRead read = earlyFirst.get(e.getKey());
            if (read == null) continue;
            String field = shortField(read.key().field());
            String finding = String.format("%s: %d read(s) of %s by a thread that had already seen "
                    + "thread '%s''s compareAndSet store %s, made before '%s' wrote %s after that swap "
                    + "(first: thread '%s'): a reader of the new state sees the field's old value",
                    read.slotName(), e.getValue(), field, read.published().threadName(),
                    read.published().valueLabel(), read.published().threadName(), field,
                    read.readerName());
            r.add(finding, new AccessSites());
            r.grades.add(new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.PROMPT, finding,
                    DetectorTrust.Evidence.OBSERVED));
            r.earlyPublication = true;
        }
        long dropped = droppedPublicationAccesses.sum();
        if (dropped > 0 && !counts.isEmpty()) {
            r.details.add(dropped + " field access(es) after a publication were over a round's cap and not judged");
        }
    }

    /** {@code a.b.Class.field} as {@code Class.field}. */
    private static String shortField(String field) {
        int dot = field.lastIndexOf('.');
        int classDot = dot <= 0 ? -1 : field.lastIndexOf('.', dot - 1);
        return classDot < 0 ? field : field.substring(classDot + 1);
    }

    /** Report produced by {@link #analyze()}. */
    public static class AtomicNonAtomicUpdateReport implements GradedFindings {
        final List<String> violations = new ArrayList<>();
        /** Where each finding's atomic was updated, by its index in {@link #violations}. */
        private final List<AccessSites> sites = new ArrayList<>();
        final List<GradedFindings.Grade> grades = new ArrayList<>();
        /** The findings as Violations, at the severity this detector states. */
        public final List<Violation> structuredViolations = new ArrayList<>();
        final List<String> details    = new ArrayList<>();
        /** Whether a finding is a state published before its field (#1961), for the fix text. */
        boolean earlyPublication;

        private void add(String finding, AccessSites where) {
            violations.add(finding);
            sites.add(where);
            structuredViolations.add(new Violation("AtomicNonAtomicUpdate", IssueSeverity.HIGH,
                    finding, where.sites(), Map.of(), Instant.now()));
        }

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() { return !violations.isEmpty(); }

        /**
         * A recorded get and set is the test saying an update was compound, so it stays a verdict.
         * A woven pair is a call shape, so it is a prompt, on {@code HEURISTIC} evidence (#1157).
         */
        @Override
        public List<GradedFindings.Grade> grades() { return List.copyOf(grades); }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder("ATOMIC NON-ATOMIC UPDATE DETECTED:\n");
            for (int i = 0; i < violations.size(); i++) {
                sites.get(i).print(sb, "  ", violations.get(i));
            }
            for (String d : details)    sb.append("    * ").append(d).append("\n");
            sb.append("  Why: A get() followed by set() on an AtomicXxx is not atomic as a compound operation — another thread\n")
              .append("       can write a new value between the get() and the set(), and that write is silently overwritten by\n")
              .append("       the set(). The result appears correct per-thread but loses the other thread's update entirely.\n")
              .append("  Fix:\n")
              .append("    - Use ref.updateAndGet(v -> v + delta) for read-modify-write on a single field\n")
              .append("    - Use compareAndSet() in a retry loop when multiple fields must change together atomically:\n")
              .append("        do { old = ref.get(); newVal = compute(old); } while (!ref.compareAndSet(old, newVal));\n")
              .append("    - For pure counters, LongAdder gives better throughput under high contention");
            if (earlyPublication) {
                sb.append("\n  Published state: a compareAndSet makes the new state visible at once, so write every field\n")
                  .append("       a reader of that state depends on before the swap, not after it (#1961)");
            }
            return sb.toString();
        }
    }
}
