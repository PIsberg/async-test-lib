package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import java.util.List;
import java.util.ArrayList;
import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.AbstractQueuedLongSynchronizer;
import java.util.concurrent.locks.AbstractQueuedSynchronizer;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Detects lock ordering violations that can cause deadlocks.
 *
 * <p>Problem: if different threads acquire locks in different orders, deadlock can occur:
 * thread A takes {@code L1} then {@code L2}, thread B takes {@code L2} then {@code L1}.
 *
 * <p>Each thread's nesting edges are recorded at acquisition time, while what it holds is still
 * known. An edge {@code held -> taken} is kept with the thread that made it and the other locks
 * that thread held at the time, its guard set. A pair is reported only when its two orders come
 * from different threads under disjoint guard sets, and a longer cycle only when its edges come
 * from pairwise different threads under pairwise disjoint guard sets (#1242). That is the
 * Goodlock rule: two nestings made under one common outer lock, a gate, cannot be in progress at
 * once, and one thread cannot deadlock with itself.
 *
 * <p>Only an acquisition that can block makes an edge into the lock it takes. A successful
 * {@code tryLock} never waits, so it can never be the waiting side of a cycle; it still counts as
 * held, so a blocking acquisition made inside it is an edge out of it. Re-entering a lock the
 * thread already holds cannot block either and makes no edge. Holds are counted, so the first
 * release of a reentrant hold leaves the lock held (#1244).
 *
 * <p>With the agent, {@code synchronized} blocks and methods are delivered too (#1243). A
 * synchronized method's exit is not woven on an exception, so a method monitor's hold is
 * re-confirmed with {@link Thread#holdsLock} before it is allowed to nest anything, and
 * {@code Object.wait} hands every hold of its monitor back and takes them again after. A woven
 * {@code Condition.await} does the same for its lock, found by {@link #heldLockOf} (#1256).
 *
 * <p>With the agent, a thread the body starts and a pool thread while it runs a task the body
 * submitted record their nestings too (#2276). They are kept apart by joins, latches and results far more
 * often than workers are, so a pair or a cycle that needs one of them counts only when the two
 * nestings were made in one round and {@link HappensBefore} orders neither before the other, and it is
 * a prompt, not a verdict: the model does not see every hand-off, not one through a flag read under a
 * lock, a {@code wait} or a {@code Condition}, nor one made in code the agent did not weave. A lock the
 * thread held when it started the other, or submitted the task, guards that work too ({@link Carried}),
 * as if it always waited for it. Work that reaches a thread another way, a stage function, a stream's
 * lambda or a coroutine, records nothing, since what orders it is not known here.
 *
 * <p>What it cannot see, and therefore may still report: two workers whose opposite nestings are
 * ordered by something other than a common lock, a latch or a hand-off (#1257). Those cannot
 * deadlock either, but an order one run took is no proof that every run does. The cycle search is
 * bounded in length and work, which can only drop a finding, never add one. It judges the edges of a
 * longer cycle two at a time, so on started threads each pair may have overlapped at another moment.
 */
public class LockOrderValidator implements RoundScoped {

    /** Labels for objects the test gave no name, numbered per kind within this detector (#860). */
    private final UnnamedLabels unnamedLabels = new UnnamedLabels();

    /**
     * The most distinct guard sets one thread keeps for one edge. Past it the thread's edge is
     * recorded as unguarded, which can add a finding but never hide one.
     */
    static final int MAX_GUARDS_PER_EDGE = 4;

    /**
     * The most points in time one thread keeps for one edge under one guard set, the latest ones. An
     * older one that is let go can only miss a pair on a thread the body started.
     */
    static final int MAX_MOMENTS = 8;

    /** The longest cycle searched for, in locks. */
    private static final int MAX_CYCLE_LENGTH = 8;

    /** Edge records the cycle search may visit in one analysis before it stops looking. */
    private static final int CYCLE_SEARCH_BUDGET = 200_000;

    private static final Guard NO_GUARD = new Guard(new IdentityKey[0], new boolean[0]);

    /** Stands for the guard sets past {@link #MAX_GUARDS_PER_EDGE}: excludes nothing, for a worker's edge. */
    private static final Guard NOT_KEPT = new Guard(new IdentityKey[0], new boolean[0]);

    /**
     * The locks a thread held, besides the two of an edge, while it made that edge: the Goodlock
     * guard set. Two edges made under guards that exclude each other cannot be in progress at once,
     * because one thread must leave its guard before the other can enter. A lock both guards hold
     * shared, a read lock, excludes nothing: two readers hold it at once (#1496).
     */
    private static final class Guard {
        final IdentityKey[] locks;
        /** Per lock, whether it was held shared. */
        final boolean[] shared;

        Guard(IdentityKey[] locks, boolean[] shared) {
            this.locks = locks;
            this.shared = shared;
        }

        /** {@return whether a thread holding this guard keeps out one holding {@code other}} */
        boolean excludes(Guard other) {
            for (int i = 0; i < locks.length; i++) {
                int there = indexOfReferent(other.locks, locks[i].referent());
                if (there >= 0 && !(shared[i] && other.shared[there])) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * One lock acquired while another was already held: {@code from} nests {@code to}.
     *
     * <p>Locks are {@link IdentityKey}s, not labels. The label was class name plus identity hash,
     * and two live locks share an identity hash often enough to matter: keyed by that label, one
     * thread nesting {@code X1} inside {@code A} and another nesting {@code A} inside {@code X2}
     * read as one pair taken both ways round, an inversion and a deadlock cycle that three
     * distinct locks cannot form.
     */
    private record LockEdge(IdentityKey from, IdentityKey to) {
        LockEdge reversed() {
            return new LockEdge(to, from);
        }
    }

    /**
     * The locks held by the thread that handed work over, and by the one that had handed work to it,
     * at that moment: while such a thread waits for the work, as {@code pool.submit(task).get()} under a
     * lock does, its lock keeps out other holders for the work as well. It does not keep apart what one
     * holder handed over, nor the work from the holder itself. Once the holder has given a lock back
     * it guards nothing ({@link #stillHeld}), unless the holder has taken it again meanwhile, which can
     * hide an inversion. Opaque outside this class; the agent's hooks carry it.
     *
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL, since = "1.17.0")
    public static final class Carried {
        private final IdentityKey[] locks;
        private final boolean[] shared;
        /** The thread that held the lock at the same index. */
        private final long[] holders;

        private Carried(IdentityKey[] locks, boolean[] shared, long[] holders) {
            this.locks = locks;
            this.shared = shared;
            this.holders = holders;
        }

        /** {@return whether both name the same holds} A new one is made at each hand-off. */
        static boolean same(@Nullable Carried one, @Nullable Carried other) {
            if (one == null || other == null) {
                return one == null && other == null;
            }
            if (!java.util.Arrays.equals(one.holders, other.holders)
                    || !java.util.Arrays.equals(one.shared, other.shared)) {
                return false;
            }
            for (int i = 0; i < one.locks.length; i++) {
                if (indexOfReferent(new IdentityKey[] {one.locks[i]}, other.locks[i].referent()) < 0) {
                    return false;
                }
            }
            return true;
        }

        /** {@return whether a lock carried here keeps {@code other} out} */
        private boolean excludes(EdgeRecord other) {
            for (int i = 0; i < locks.length; i++) {
                int there = indexOfReferent(other.guard.locks, locks[i].referent());
                if (there >= 0 && other.threadId != holders[i] && !(shared[i] && other.guard.shared[there])) {
                    return true;
                }
                if (other.carried != null && other.carried.heldByAnother(locks[i].referent(), holders[i], shared[i])) {
                    return true;
                }
            }
            return false;
        }

        private boolean heldByAnother(Object lock, long holder, boolean sharedThere) {
            int here = indexOfReferent(locks, lock);
            return here >= 0 && holders[here] != holder && !(shared[here] && sharedThere);
        }
    }

    /** One thread's record of one edge: which thread made it, holding what else, and when. */
    private static final class EdgeRecord {
        final long threadId;
        /** Whether the thread works for the run without being one of its workers. */
        final boolean helper;
        final Guard guard;
        final @Nullable Carried carried;
        private final HappensBefore.Stamp[] stamps;
        private final int[] rounds;

        EdgeRecord(long threadId, boolean helper, Guarded guarded) {
            this.threadId = threadId;
            this.helper = helper;
            this.guard = guarded.guard;
            this.carried = guarded.carried;
            this.stamps = java.util.Arrays.copyOf(guarded.stamps, guarded.kept());
            this.rounds = java.util.Arrays.copyOf(guarded.rounds, guarded.kept());
        }

        /** Whether this edge and {@code other} could be in progress at once. */
        boolean concurrentWith(EdgeRecord other) {
            return threadId != other.threadId && !guard.excludes(other.guard)
                    && ((!helper && !other.helper)
                        || (!keepsOut(carried, other) && !keepsOut(other.carried, this) && unorderedWith(other)));
        }

        private static boolean keepsOut(@Nullable Carried carried, EdgeRecord other) {
            return carried != null && carried.excludes(other);
        }

        /**
         * {@return whether both were made in one round at moments neither of which is known to come
         * before the other} Under a guard that was not kept nothing is known, and the answer is no.
         */
        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // the one marker, by identity
        private boolean unorderedWith(EdgeRecord other) {
            if (guard == NOT_KEPT || other.guard == NOT_KEPT) {
                return false;
            }
            for (int i = 0; i < stamps.length; i++) {
                for (int j = 0; j < other.stamps.length; j++) {
                    if (rounds[i] == other.rounds[j]
                            && !HappensBefore.ordered(threadId, stamps[i], other.threadId, other.stamps[j])
                            && !HappensBefore.ordered(other.threadId, other.stamps[j], threadId, stamps[i])) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    /** A guard set one thread made one edge under, and the last moments it did. */
    private static final class Guarded {
        final Guard guard;
        final @Nullable Carried carried;
        /** The thread's clock at each moment, and the round, at the same index. */
        private HappensBefore.Stamp[] stamps;
        private int[] rounds;
        /** How many distinct moments were seen; past {@link #MAX_MOMENTS} each replaces the oldest. */
        private int seen;

        Guarded(Guard guard, @Nullable Carried carried, HappensBefore.Stamp stamp, int round) {
            this.guard = guard;
            this.carried = carried;
            this.stamps = new HappensBefore.Stamp[] {stamp};
            this.rounds = new int[] {round};
            this.seen = 1;
        }

        int kept() {
            return Math.min(seen, MAX_MOMENTS);
        }

        /** A stamp is one object until the thread's next release or acquire, so a repeat costs a compare. */
        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // the snapshot, by identity
        void at(HappensBefore.Stamp stamp, int round) {
            int last = (seen - 1) % MAX_MOMENTS;
            if (stamps[last] == stamp && rounds[last] == round) {
                return;
            }
            int next = seen % MAX_MOMENTS;
            if (next == stamps.length) {
                stamps = java.util.Arrays.copyOf(stamps, next * 2);
                rounds = java.util.Arrays.copyOf(rounds, next * 2);
            }
            stamps[next] = stamp;
            rounds[next] = round;
            seen++;
            if (seen == 2 * MAX_MOMENTS) {
                seen = MAX_MOMENTS; // the same slot comes next, and the count never overflows
            }
        }
    }

    /** The guard sets one thread made one edge under. Guarded by the owning sequence's monitor. */
    private static final class EdgeGuards {
        final IdentityKey to;
        final List<Guarded> guards = new ArrayList<>(2);

        EdgeGuards(IdentityKey to) {
            this.to = to;
        }
    }

    /**
     * One thread's holds and edges. Written only by its own thread, under its own monitor, which
     * analysis also takes, so the arrays need nothing stronger.
     */
    private static final class LockSequence {
        final long threadId;
        /**
         * Whether the thread works for the run without being one of its workers: the body started it,
         * or it runs a task the body submitted. It may live as long as its pool, so an exit the agent
         * did not see must not leave a lock held for good: each hold is asked about before it nests
         * anything, and one that cannot be asked guards but nests nothing.
         */
        final boolean helper;
        /** The thread of a helper, to tell when it has ended. */
        private final @Nullable WeakReference<Thread> thread;
        /** What the thread that handed over a helper's present work held. Used by its own thread only. */
        @Nullable Carried carried;
        /** Locks this thread holds right now, oldest first. The only sound basis for an edge. */
        private Object[] heldLocks = new Object[8];
        /** A key per held lock, made the first time an edge needs one. */
        private @Nullable IdentityKey[] heldKeys = new IdentityKey[8];
        private int[] holdCounts = new int[8];
        /** Whether the hold must be re-confirmed with {@link Thread#holdsLock} before use. */
        private boolean[] confirm = new boolean[8];
        /** Whether the hold is shared, a read lock, which other threads' shared holds overlap (#1496). */
        private boolean[] shared = new boolean[8];
        /**
         * How many of a hold's counted acquisitions were exclusive: a hold is shared exactly when
         * none is, so a writer that downgrades to its read lock is a reader again once the write
         * side is released (#1510).
         */
        private int[] exclusiveCounts = new int[8];
        private int size;
        private int confirmed;
        /**
         * Edges observed on this thread, by outer then inner lock: recorded at acquisition time,
         * when we can still see what was held. Deriving them afterwards from a flat acquisition
         * history cannot work: consecutive entries are not necessarily nested, and a released
         * lock leaves no trace.
         */
        final Map<IdentityKey, Map<IdentityKey, EdgeGuards>> edges = new ConcurrentHashMap<>();

        LockSequence(long threadId, boolean helper) {
            this.threadId = threadId;
            this.helper = helper;
            this.thread = helper ? new WeakReference<>(Thread.currentThread()) : null;
        }

        /** {@return whether nothing was recorded that a finding could use, by a helper that has ended} */
        boolean isSpent() {
            if (thread == null || !edges.isEmpty()) {
                return false;
            }
            Thread ran = thread.get();
            return ran == null || !ran.isAlive();
        }

        /** {@return the locks this thread holds and those its own work came with, {@code null} for none} */
        @Nullable Carried handOver(@Nullable Carried carried) {
            dropStaleHolds();
            int more = carried == null ? 0 : carried.locks.length;
            if (size + more == 0) {
                return null;
            }
            IdentityKey[] locks = new IdentityKey[size + more];
            boolean[] modes = new boolean[size + more];
            long[] holders = new long[size + more];
            for (int i = 0; i < size; i++) {
                locks[i] = keyAt(i);
                modes[i] = shared[i];
                holders[i] = threadId;
            }
            if (carried != null) {
                System.arraycopy(carried.locks, 0, locks, size, more);
                System.arraycopy(carried.shared, 0, modes, size, more);
                System.arraycopy(carried.holders, 0, holders, size, more);
            }
            return new Carried(locks, modes, holders);
        }

        /** {@return whether {@link #heldByCurrentThread} can tell for {@code lock}} */
        private static boolean answers(Object lock) {
            return lock instanceof ReentrantLock || lock instanceof ReentrantReadWriteLock
                    || !(lock instanceof java.util.concurrent.locks.Lock
                        || lock instanceof java.util.concurrent.locks.ReadWriteLock
                        || lock instanceof java.util.concurrent.locks.StampedLock
                        || lock instanceof AbstractQueuedSynchronizer
                        || lock instanceof AbstractQueuedLongSynchronizer);
        }

        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // locks are tracked by identity
        int indexOf(Object lock) {
            for (int i = size - 1; i >= 0; i--) {
                if (heldLocks[i] == lock) {
                    return i;
                }
            }
            return -1;
        }

        IdentityKey keyAt(int index) {
            IdentityKey key = heldKeys[index];
            if (key == null) {
                key = new IdentityKey(heldLocks[index]);
                heldKeys[index] = key;
            }
            return key;
        }

        /**
         * Drops the confirmed holds this thread no longer has: an exception left a synchronized
         * method, whose exit is not seen. A hold taken back after a wait is confirmed too, and may be
         * a {@code ReentrantLock} or {@code ReentrantReadWriteLock} reacquired by
         * {@code Condition.await()}, which {@link Thread#holdsLock} cannot see (#1496).
         */
        void dropStaleHolds() {
            if (confirmed == 0) {
                return;
            }
            for (int i = size - 1; i >= 0; i--) {
                if (confirm[i] && !heldByCurrentThread(heldLocks[i])) {
                    removeAt(i);
                }
            }
        }

        /** {@return whether the calling thread holds {@code lock}, asked the way its type answers} */
        private static boolean heldByCurrentThread(Object lock) {
            if (lock instanceof ReentrantLock reentrant) {
                return reentrant.isHeldByCurrentThread();
            }
            if (lock instanceof ReentrantReadWriteLock readWrite) {
                return readWrite.isWriteLockedByCurrentThread() || readWrite.getReadHoldCount() > 0;
            }
            return Thread.holdsLock(lock);
        }

        void acquire(Object lock, boolean blocking, boolean unseenExit, boolean sharedHold, int round) {
            dropStaleHolds();
            boolean confirmHold = unseenExit || (helper && answers(lock));
            int index = indexOf(lock);
            if (index >= 0) {
                // Re-entering a held lock cannot block, so nothing is nested by it. A writer that
                // also reads keeps its hold exclusive.
                holdCounts[index]++;
                markConfirm(index, confirmHold);
                if (!sharedHold) {
                    exclusiveCounts[index]++;
                }
                shared[index] = exclusiveCounts[index] == 0;
                return;
            }
            IdentityKey key = null;
            if (blocking) {
                // Every lock still held is nested by the one we are taking now: "while holding
                // `held`, this thread wants `lock`", the relation that deadlocks when another
                // thread does the reverse. Locks already released impose no ordering.
                for (int held = 0; held < size; held++) {
                    if (!helper || answers(heldLocks[held])) {
                        key = recordEdge(held, lock, key, round);
                    }
                }
            }
            push(lock, key, confirmHold, sharedHold);
        }

        private IdentityKey recordEdge(int held, Object lock, @Nullable IdentityKey made, int round) {
            IdentityKey from = keyAt(held);
            Map<IdentityKey, EdgeGuards> out = edges.get(from);
            if (out == null) {
                out = edges.computeIfAbsent(from, k -> new ConcurrentHashMap<>(4));
            }
            // The reused lookup key is forgotten as a worker leaves the run; a pool thread would keep it.
            IdentityKey known = made == null && helper ? new IdentityKey(lock) : made;
            EdgeGuards guards = out.get(known != null ? known : IdentityKey.lookup(lock));
            IdentityKey key = known;
            if (guards == null) {
                guards = out.computeIfAbsent(key != null ? key : new IdentityKey(lock), EdgeGuards::new);
                key = guards.to;
            } else if (key == null) {
                key = guards.to;
            }
            recordGuard(guards, held, round);
            return key;
        }

        /** Adds the locks held now, other than {@code skip}, as a guard set of the edge. */
        private void recordGuard(EdgeGuards edge, int skip, int round) {
            List<Guarded> guards = edge.guards;
            HappensBefore.Stamp now = HappensBefore.current();
            for (int i = 0; i < guards.size(); i++) { // NOPMD ForLoopCanBeForeach - no Iterator on the record path
                if (isGuardNow(guards.get(i).guard, skip) && Carried.same(guards.get(i).carried, carried)) {
                    guards.get(i).at(now, round);
                    return;
                }
            }
            if (guards.size() < MAX_GUARDS_PER_EDGE) {
                guards.add(new Guarded(guardNow(skip), carried, now, round));
            } else if (guards.size() == MAX_GUARDS_PER_EDGE) {
                guards.add(new Guarded(NOT_KEPT, null, now, round)); // too many: unguarded can only add a finding
            }
        }

        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // locks are tracked by identity
        private boolean isGuardNow(Guard guard, int skip) {
            if (guard == NOT_KEPT || guard.locks.length != size - 1) {
                return false;
            }
            for (int i = 0; i < size; i++) {
                if (i == skip) {
                    continue;
                }
                int there = indexOfReferent(guard.locks, heldLocks[i]);
                if (there < 0 || guard.shared[there] != shared[i]) {
                    return false;
                }
            }
            return true;
        }

        private Guard guardNow(int skip) {
            if (size == 1) {
                return NO_GUARD;
            }
            IdentityKey[] locks = new IdentityKey[size - 1];
            boolean[] modes = new boolean[size - 1];
            int at = 0;
            for (int i = 0; i < size; i++) {
                if (i != skip) {
                    locks[at] = keyAt(i);
                    modes[at] = shared[i];
                    at++;
                }
            }
            return new Guard(locks, modes);
        }

        private void push(Object lock, @Nullable IdentityKey key, boolean confirmHold, boolean sharedHold) {
            if (size == heldLocks.length) {
                int grown = size * 2;
                heldLocks = java.util.Arrays.copyOf(heldLocks, grown);
                heldKeys = java.util.Arrays.copyOf(heldKeys, grown);
                holdCounts = java.util.Arrays.copyOf(holdCounts, grown);
                confirm = java.util.Arrays.copyOf(confirm, grown);
                shared = java.util.Arrays.copyOf(shared, grown);
                exclusiveCounts = java.util.Arrays.copyOf(exclusiveCounts, grown);
            }
            heldLocks[size] = lock;
            heldKeys[size] = key;
            holdCounts[size] = 1;
            confirm[size] = false;
            shared[size] = sharedHold;
            exclusiveCounts[size] = sharedHold ? 0 : 1;
            size++;
            markConfirm(size - 1, confirmHold);
        }

        private void markConfirm(int index, boolean confirmHold) {
            if (confirmHold && !confirm[index]) {
                confirm[index] = true;
                confirmed++;
            }
        }

        void release(Object lock) {
            int index = indexOf(lock);
            if (index < 0) {
                return;
            }
            holdCounts[index]--;
            if (holdCounts[index] == 0) {
                removeAt(index);
                return;
            }
            // Which side went is not known: the hold stays exclusive while it can be (#1510).
            exclusiveCounts[index] = Math.min(exclusiveCounts[index], holdCounts[index]);
            shared[index] = exclusiveCounts[index] == 0;
        }

        /** One release of {@code lock}, of its shared side or its exclusive one (#1510). */
        void release(Object lock, boolean sharedRelease) {
            int index = indexOf(lock);
            if (index < 0) {
                return;
            }
            holdCounts[index]--;
            if (holdCounts[index] == 0) {
                removeAt(index);
                return;
            }
            if (!sharedRelease && exclusiveCounts[index] > 0) {
                exclusiveCounts[index]--;
            }
            exclusiveCounts[index] = Math.min(exclusiveCounts[index], holdCounts[index]);
            shared[index] = exclusiveCounts[index] == 0;
        }

        int releaseAll(Object lock) {
            int index = indexOf(lock);
            if (index < 0) {
                return 0;
            }
            int holds = holdCounts[index];
            removeAt(index);
            return holds;
        }

        /** Ends every hold that closing {@code closed} may release (#2097). */
        void releaseOwnedBy(Object closed) {
            for (int i = size - 1; i >= 0; i--) {
                if (HeldLocks.closes(closed, heldLocks[i])) {
                    removeAt(i);
                }
            }
        }

        void setHolds(Object lock, int holds) {
            int index = indexOf(lock);
            if (index >= 0) {
                holdCounts[index] = holds;
            }
        }

        private void removeAt(int index) {
            if (confirm[index]) {
                confirmed--;
            }
            int tail = size - index - 1;
            System.arraycopy(heldLocks, index + 1, heldLocks, index, tail);
            System.arraycopy(heldKeys, index + 1, heldKeys, index, tail);
            System.arraycopy(holdCounts, index + 1, holdCounts, index, tail);
            System.arraycopy(confirm, index + 1, confirm, index, tail);
            System.arraycopy(shared, index + 1, shared, index, tail);
            System.arraycopy(exclusiveCounts, index + 1, exclusiveCounts, index, tail);
            size--;
            heldLocks[size] = null;
            heldKeys[size] = null;
            confirm[size] = false;
            shared[size] = false;
            exclusiveCounts[size] = 0;
        }
    }

    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // locks are tracked by identity
    private static int indexOfReferent(IdentityKey[] keys, Object lock) {
        for (int i = 0; i < keys.length; i++) {
            if (keys[i].referent() == lock) {
                return i;
            }
        }
        return -1;
    }

    /**
     * How the report names each lock it has printed: its class and a number, assigned by the first
     * report that names the lock and kept for every later one. Filled only by analysis, so the
     * record path never touches it.
     */
    private final Map<IdentityKey, String> labels = new ConcurrentHashMap<>();

    /**
     * {@return how the report names {@code lock}}, such as {@code ReentrantLock@4}. Not the identity
     * hash it was: two locks share one often enough that a report printed two inversions as one line
     * and two locks on a cycle as one (#854).
     */
    private String label(IdentityKey lock) {
        return labels.computeIfAbsent(lock, k -> unnamedLabels.next(k.referent().getClass().getSimpleName()));
    }

    private final Map<Long, LockSequence> threadLockOrders = new ConcurrentHashMap<>();

    /**
     * Set once a lock a {@code close()} may release was acquired (#2097), so a run that holds none
     * pays one volatile read per woven close rather than a lookup and a monitor.
     */
    private volatile boolean closableLocks;
    private volatile boolean enabled = true;

    /** {@return the calling thread's sequence, or {@code null} when it has recorded nothing}. */
    private @Nullable LockSequence existingSequence() {
        return threadLockOrders.get(Thread.currentThread().threadId());
    }

    /** {@return the calling thread's sequence, made on its first acquisition}. */
    private LockSequence sequence() {
        LockSequence sequence = existingSequence();
        return sequence != null ? sequence
                : threadLockOrders.computeIfAbsent(Thread.currentThread().threadId(),
                        id -> new LockSequence(id, false));
    }

    /** The round in progress, counted up at each {@link #markInvocationStart}. */
    private final AtomicInteger rounds = new AtomicInteger();

    /** A thread started under a lock, to tell when it has ended, and what the one that started it held. */
    private record Started(WeakReference<Thread> thread, Carried carried) {
        boolean hasEnded() {
            Thread child = thread.get();
            return child == null || child.getState() == Thread.State.TERMINATED;
        }
    }

    /** The threads started under a lock, by thread id. */
    private final Map<Long, Started> startedUnder = new ConcurrentHashMap<>();

    /**
     * Rounds never overlap, so nestings on a thread the body started pair within one round only. What
     * a thread that has ended left without an edge goes, so a body that starts one each time does not
     * add to the run.
     */
    @Override
    public void markInvocationStart() {
        rounds.incrementAndGet();
        threadLockOrders.values().removeIf(LockSequence::isSpent);
        startedUnder.values().removeIf(Started::hasEnded);
    }

    /** The task a pool thread runs for a run, and what its submitter held. */
    private record TaskScope(LockOrderValidator validator, @Nullable Carried carried) {
    }

    /** The task the calling thread runs, set and cleared around it by {@link #taskStarting}. */
    private static final ThreadLocal<TaskScope> TASK = new ThreadLocal<>();

    /**
     * {@return what the calling thread holds, for work it is about to hand over, or {@code null}}
     *
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL, since = "1.17.0")
    public @Nullable Carried handingOver() {
        if (!enabled) {
            return null;
        }
        Carried carried = stillHeld(broughtAlong());
        LockSequence sequence = existingSequence();
        if (sequence == null) {
            return carried;
        }
        synchronized (sequence) {
            return sequence.handOver(carried);
        }
    }

    /** {@return what the calling thread's present work was handed over under, {@code null} for nothing} */
    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // a validator per run, by identity
    private @Nullable Carried broughtAlong() {
        TaskScope scope = TASK.get();
        if (scope != null && scope.validator == this) {
            return scope.carried;
        }
        Started started = startedUnder.isEmpty() ? null : startedUnder.get(Thread.currentThread().threadId());
        return started == null ? null : started.carried;
    }

    /**
     * {@return {@code carried} without the locks their holder has given back} A lock taken only to start
     * the work, as a synchronized {@code start()} does, keeps nobody out once that method has returned.
     * Called without the monitor of any sequence, since it takes each holder's.
     */
    private @Nullable Carried stillHeld(@Nullable Carried carried) {
        if (carried == null) {
            return null;
        }
        int count = carried.locks.length;
        IdentityKey[] locks = new IdentityKey[count];
        boolean[] modes = new boolean[count];
        long[] holders = new long[count];
        int kept = 0;
        for (int i = 0; i < count; i++) {
            if (isHolding(carried.holders[i], carried.locks[i].referent())) {
                locks[kept] = carried.locks[i];
                modes[kept] = carried.shared[i];
                holders[kept] = carried.holders[i];
                kept++;
            }
        }
        if (kept == count) {
            return carried;
        }
        return kept == 0 ? null : new Carried(java.util.Arrays.copyOf(locks, kept),
                java.util.Arrays.copyOf(modes, kept), java.util.Arrays.copyOf(holders, kept));
    }

    /**
     * Called on the starting thread before {@code child}, which will work for this run, starts.
     *
     * @param child the thread about to start
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL, since = "1.17.0")
    public void threadStarting(Thread child) {
        Carried carried = handingOver();
        if (carried != null) {
            startedUnder.put(child.threadId(), new Started(new WeakReference<>(child), carried));
        }
    }

    /**
     * Called on the thread that starts to run a task handed over in a run.
     *
     * @param validator the validator of the run that submitted it, {@code null} for none
     * @param carried   what {@link #handingOver} returned where it was submitted
     * @return the task the thread was running, for {@link #taskEnded}
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL, since = "1.17.0")
    public static @Nullable Object taskStarting(@Nullable LockOrderValidator validator, @Nullable Carried carried) {
        TaskScope outer = TASK.get();
        if (validator != null) {
            TASK.set(new TaskScope(validator, carried));
        } else if (outer != null) {
            TASK.remove();
        }
        return outer;
    }

    /**
     * Ends what {@link #taskStarting} began.
     *
     * @param outer what it returned
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL, since = "1.17.0")
    public static void taskEnded(@Nullable Object outer) {
        if (outer instanceof TaskScope scope) {
            TASK.set(scope);
        } else {
            TASK.remove();
        }
    }

    /**
     * {@return this validator, to record on as a helper, when the calling thread runs a task that was
     * submitted in this run, or {@code null}}: a thread lent to the run in another way records nothing.
     *
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL, since = "1.17.0")
    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // a validator per run, by identity
    public @Nullable LockOrderValidator inTask() {
        TaskScope scope = TASK.get();
        return scope == null || scope.validator != this ? null : onHelperThread();
    }

    /**
     * {@return this validator, to record on as a helper} The calling thread was started by this run's code.
     *
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL, since = "1.17.0")
    public LockOrderValidator onStartedThread() {
        return onHelperThread();
    }

    /** {@return whether the thread with that id has {@code lock} on its record of held locks} */
    private boolean isHolding(long threadId, Object lock) {
        LockSequence holder = threadLockOrders.get(threadId);
        if (holder == null) {
            return false;
        }
        synchronized (holder) {
            return holder.indexOf(lock) >= 0;
        }
    }

    /** Declares that the calling thread works for this run without being one of its workers. */
    private LockOrderValidator onHelperThread() {
        if (enabled) {
            Carried carried = stillHeld(broughtAlong());
            LockSequence sequence = existingSequence();
            if (sequence == null) {
                sequence = threadLockOrders.computeIfAbsent(Thread.currentThread().threadId(),
                        id -> new LockSequence(id, true));
            }
            sequence.carried = carried;
        }
        return this;
    }

    /**
     * Record a lock acquisition that may have blocked, such as {@code lock()} or entering a
     * {@code synchronized} block. Same as {@code recordLockAcquisition(lock, true)}.
     *
     * @param lock the lock being recorded, tracked by identity rather than equality
     */
    public void recordLockAcquisition(Object lock) {
        recordLockAcquisition(lock, true);
    }

    /**
     * Record a lock acquisition.
     *
     * <p>Pass {@code blocking = false} for an acquisition that cannot wait, a successful
     * {@code tryLock()} or timed {@code tryLock}: the lock counts as held, so a blocking
     * acquisition inside it is nested by it, but no edge is recorded into it, because it can
     * never be the waiting side of a deadlock.
     *
     * @param lock     the lock being recorded, tracked by identity rather than equality
     * @param blocking whether the acquisition could have waited for another thread
     * @since 1.14.3
     */
    public void recordLockAcquisition(Object lock, boolean blocking) {
        recordLockAcquisition(lock, blocking, false);
    }

    /**
     * Record a lock acquisition, saying whether the hold is shared.
     *
     * <p>A shared hold, a {@code ReentrantReadWriteLock}'s read lock, does not keep out another
     * thread's shared hold of the same lock, so two edges each made while reading it can still be
     * in progress at once and deadlock. It does keep out a writer. Before #1496 every hold counted
     * as exclusive, so two readers' inverted nesting under one read lock was never reported.
     *
     * @param lock     the lock being recorded, tracked by identity rather than equality; for a
     *                 read-write lock's view, its owner, so the read and write sides are one lock
     * @param blocking whether the acquisition could have waited for another thread
     * @param shared   whether the hold admits other threads' shared holds at the same time
     * @since 1.15.0
     */
    public void recordLockAcquisition(Object lock, boolean blocking, boolean shared) {
        if (!enabled || lock == null) return;
        if (!closableLocks && HeldLocks.closable(lock)) {
            closableLocks = true;
        }
        LockSequence sequence = sequence();
        synchronized (sequence) {
            sequence.acquire(lock, blocking, false, shared, rounds.get());
        }
    }

    /**
     * Record that the calling thread has entered a {@code synchronized} method holding
     * {@code monitor}. The exit of such a method is not seen when an exception leaves it, so this
     * hold is re-confirmed with {@link Thread#holdsLock} before it nests anything.
     *
     * @param monitor the monitor the method holds
     * @since 1.14.3
     */
    public void recordMethodMonitorAcquisition(Object monitor) {
        if (!enabled || monitor == null) return;
        LockSequence sequence = sequence();
        synchronized (sequence) {
            sequence.acquire(monitor, true, true, false, rounds.get());
        }
    }

    /**
     * Record lock release. One release undoes one acquisition: a lock acquired twice is held
     * until it has been released twice.
     *
     * @param lock the lock being recorded, tracked by identity rather than equality
     */
    public void recordLockRelease(Object lock) {
        if (!enabled || lock == null) return;
        LockSequence sequence = existingSequence();
        if (sequence != null) {
            synchronized (sequence) {
                sequence.release(lock);
            }
        }
    }

    /**
     * Record that the calling thread is closing {@code closed}, which may release locks declared
     * in its class without {@code unlock()} (#2097). Each such hold ends here, matched as
     * {@link HeldLocks#ownerClosed(Object)} matches it, so it nests nothing taken after the close;
     * kept, it invented an edge into every later lock and could gate a real inversion.
     *
     * @param closed the object being closed
     * @since 1.15.2
     */
    public void recordOwnerClosed(Object closed) {
        if (!enabled || closed == null || !closableLocks) return;
        LockSequence sequence = existingSequence();
        if (sequence != null) {
            synchronized (sequence) {
                sequence.releaseOwnedBy(closed);
            }
        }
    }

    /**
     * Record a lock release, saying which side was released (#1510).
     *
     * <p>A {@code ReentrantReadWriteLock}'s write lock released while its read lock is still held is
     * a downgrade: the thread holds only the read lock from then on, which another reader holds at
     * once. {@link #recordLockRelease(Object)} cannot tell, so it keeps such a hold exclusive, which
     * can only miss an inversion between readers; this form makes the hold shared again.
     *
     * @param lock   the lock being recorded, tracked by identity rather than equality
     * @param shared whether the released side was the shared one, a read lock
     * @since 1.15.0
     */
    public void recordLockRelease(Object lock, boolean shared) {
        if (!enabled || lock == null) return;
        LockSequence sequence = existingSequence();
        if (sequence != null) {
            synchronized (sequence) {
                sequence.release(lock, shared);
            }
        }
    }

    /**
     * Record that the calling thread is about to wait on {@code monitor}, which lets every hold of
     * it go until the wait returns.
     *
     * @param monitor the monitor being waited on
     * @return the holds let go, to pass to {@link #recordReacquireAfterWait}
     * @since 1.14.3
     */
    public int recordReleaseForWait(Object monitor) {
        if (!enabled || monitor == null) return 0;
        LockSequence sequence = existingSequence();
        if (sequence == null) {
            return 0;
        }
        synchronized (sequence) {
            return sequence.releaseAll(monitor);
        }
    }

    /**
     * {@return the lock {@code condition} belongs to among those the calling thread is recorded
     * holding, or {@code null}} For a woven {@code Condition.await}, which lets that lock go for
     * the wait (#1256): pass it to {@link #recordReleaseForWait} and
     * {@link #recordReacquireAfterWait}.
     *
     * <p>A {@code ReentrantLock}, or a {@code ReentrantReadWriteLock}, which is the validator's
     * identity for both of its views, answers {@code hasWaiters} for its own conditions and throws
     * {@code IllegalArgumentException} for any other, so the owner is found without weaving
     * {@code newCondition}, as {@code ControlledSchedule.lockOf} finds it. The newest hold is asked
     * first: a condition is almost always awaited on the lock taken last, so the probe rarely
     * throws. Each candidate is asked only while the calling thread holds it, which
     * {@code hasWaiters} requires.
     *
     * @param condition the condition about to be awaited
     * @since 1.14.3
     */
    public @Nullable Object heldLockOf(Condition condition) {
        if (!enabled || condition == null) return null;
        LockSequence sequence = existingSequence();
        if (sequence == null) {
            return null;
        }
        synchronized (sequence) {
            for (int i = sequence.size - 1; i >= 0; i--) {
                Object held = sequence.heldLocks[i];
                try {
                    if (held instanceof ReentrantLock lock && lock.isHeldByCurrentThread()) {
                        lock.hasWaiters(condition);
                        return lock;
                    }
                    if (held instanceof ReentrantReadWriteLock lock && lock.isWriteLockedByCurrentThread()) {
                        lock.hasWaiters(condition);
                        return lock;
                    }
                } catch (IllegalArgumentException notItsOwn) { // NOPMD - the probe: another lock's condition
                    // keep looking
                }
            }
            return null;
        }
    }

    /**
     * Record that a wait on {@code monitor} has returned and taken its holds back. Taking the
     * monitor back can block, so it is nested by whatever else the thread still holds.
     *
     * @param monitor the monitor waited on
     * @param holds   what {@link #recordReleaseForWait} returned
     * @since 1.14.3
     */
    public void recordReacquireAfterWait(Object monitor, int holds) {
        if (!enabled || monitor == null || holds <= 0) return;
        LockSequence sequence = sequence();
        synchronized (sequence) {
            sequence.acquire(monitor, true, true, false, rounds.get());
            sequence.setHolds(monitor, holds);
        }
    }

    /**
     * A wait the calling thread entered while still holding other locks (#1972): what it waited on
     * and the locks it kept. Opaque outside this class; the agent's hooks hand it back.
     *
     * @since 1.15.2
     */
    public static final class HeldThroughWait {
        /** The waiter's run's validator, which the finding goes to whoever blocked. */
        private final LockOrderValidator owner;
        private final String waiter;
        private final String waitedOn;
        private final IdentityKey[] held;
        /** Set by the waiter in the finally of its wait, before it can release any lock it kept. */
        private volatile boolean ended;
        /** Threads about to block on a lock this wait holds, made on the first; guarded by {@code this}. */
        private @Nullable List<Blocking> blocking;

        HeldThroughWait(LockOrderValidator owner, String waiter, String waitedOn, IdentityKey[] held) {
            this.owner = owner;
            this.waiter = waiter;
            this.waitedOn = waitedOn;
            this.held = held;
        }

        /**
         * Remembers {@code thread}, replacing what it registered before, so a thread that comes back
         * is judged from its latest attempt. When the list is full, threads no longer queued on their
         * lock make room: they got the lock or left, and are not blocked behind this wait.
         */
        @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // threads, by identity
        private synchronized void blocking(Blocking thread) {
            if (blocking == null) {
                blocking = new ArrayList<>(2);
            }
            blocking.removeIf(b -> b.thread() == thread.thread());
            if (blocking.size() >= MAX_BLOCKING_PER_WAIT) {
                blocking.removeIf(b -> !queuedOn(b.lock().referent(), b.thread()));
            }
            if (blocking.size() < MAX_BLOCKING_PER_WAIT) {
                blocking.add(thread);
            }
        }

        private synchronized List<Blocking> blocking() {
            return blocking == null ? List.of() : List.copyOf(blocking);
        }
    }

    /** The most threads one wait remembers as about to block behind it; past it the rest are not judged. */
    private static final int MAX_BLOCKING_PER_WAIT = 16;

    /** A thread about to block on {@code lock}, held through a wait, from {@code startNanos}. */
    private record Blocking(Thread thread, IdentityKey lock, long startNanos) {
    }

    /** A thread found queued on a lock when the wait its holder kept it through ended. */
    private record LockedOutBehindWait(IdentityKey lock, String waitedOn, String waiter, String blocked,
                                       long blockedMillis, boolean stillWaiting) {
    }

    /**
     * The waits in progress that hold each lock, by lock, across every run: the thread that blocks
     * on such a lock may work for no run at all, as sshj's transport reader, started before the
     * first round, does not, so it finds the wait here and the finding goes to the waiter's run.
     * Empty while no thread of any run waits holding a lock.
     */
    private static final Map<IdentityKey, HeldThroughWait> HELD_THROUGH_WAITS = new ConcurrentHashMap<>();

    /** A lock and the kind of wait it was held through: one finding each. */
    private record LockAndWait(IdentityKey lock, String waitedOn) {
    }

    /** One finding per lock and kind of wait, formatted at analysis, where labels are made. */
    private final Map<LockAndWait, LockedOutBehindWait> lockedOutBehindWaits = new ConcurrentHashMap<>();

    /**
     * Record that the calling thread is about to wait on {@code waitedOn} (#1972). Every lock it
     * holds other than the one the wait lets go stays held until the wait returns, so a thread that
     * needs one of them to signal the waiter cannot.
     *
     * <p>The holds are read from {@link HeldLocks}, which every woven thread keeps, so a thread the
     * run's code started is seen as a worker is: sshj's reader threads are such threads. Only a lock
     * the thread can be asked about is kept, a {@code ReentrantLock} or {@code ReentrantReadWriteLock}
     * it really holds, or a monitor {@link Thread#holdsLock} says it holds (#2099), and never the
     * lock a {@code Condition} belongs to or the monitor an {@code Object.wait} is on, which the wait
     * lets go: a record of a lock the waiter did not hold could meet an unrelated wait that happened
     * to end. A thread blocked entering such a monitor is seen only through the hook woven before a
     * {@code MONITORENTER}, which {@code fields=true} adds; entering a {@code synchronized} method
     * has no such hook.
     *
     * @param waitedOn the monitor or condition waited on, named in the finding by its class
     * @return the wait, to pass to {@link #recordWaitEnded}, or {@code null} when the thread holds
     *         nothing else it can be asked about
     * @since 1.15.2
     */
    public @Nullable HeldThroughWait recordWaitStarted(Object waitedOn) {
        if (!enabled || waitedOn == null) return null;
        int depth = HeldLocks.depth();
        if (depth == 0 || (!(waitedOn instanceof Condition) && !Thread.holdsLock(waitedOn))) {
            return null; // a monitor wait made without the monitor throws and never waits
        }
        IdentityKey[] held = null;
        int count = 0;
        for (int i = 0; i < depth; i++) {
            Object lock = HeldLocks.heldFromTop(i);
            if (lock != null && heldThroughTheWait(lock, waitedOn)) {
                if (held == null) {
                    held = new IdentityKey[depth - i];
                }
                held[count] = new IdentityKey(lock);
                count++;
            }
        }
        if (held == null) {
            return null;
        }
        HeldThroughWait wait = new HeldThroughWait(this, Thread.currentThread().getName(),
                waitedOn.getClass().getSimpleName(), java.util.Arrays.copyOf(held, count));
        for (IdentityKey lock : wait.held) {
            HELD_THROUGH_WAITS.put(lock, wait);
        }
        return wait;
    }

    /**
     * {@return whether the calling thread holds {@code lock}, asked of the lock itself, and keeps it
     * through a wait on {@code waitedOn}} A lock that cannot be asked is left out.
     */
    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // the monitor waited on, by identity
    private static boolean heldThroughTheWait(Object lock, Object waitedOn) {
        if (lock == waitedOn) {
            return false;
        }
        try {
            if (lock instanceof ReentrantLock reentrant) {
                if (!reentrant.isHeldByCurrentThread()) {
                    return false;
                }
                if (waitedOn instanceof Condition condition) {
                    reentrant.hasWaiters(condition);
                    return false; // its own condition: the await lets it go
                }
                return true;
            }
            if (lock instanceof ReentrantReadWriteLock readWrite) {
                if (readWrite.isWriteLockedByCurrentThread()) {
                    if (waitedOn instanceof Condition condition) {
                        readWrite.hasWaiters(condition);
                        return false;
                    }
                    return true;
                }
                return readWrite.getReadHoldCount() > 0;
            }
            // A monitor the thread still holds, other than the one a monitor wait lets go (#2099).
            // Another kind of Lock cannot be asked, and is left out.
            return !(lock instanceof java.util.concurrent.locks.Lock)
                    && !(lock instanceof java.util.concurrent.locks.ReadWriteLock)
                    && Thread.holdsLock(lock);
        } catch (IllegalArgumentException notItsCondition) { // NOPMD - the probe: another lock's condition
            // Only an AQS condition is answered for: any other Condition, a wrapper around this
            // lock's own one among them, is refused the same way, and may let this lock go.
            return waitedOn instanceof AbstractQueuedSynchronizer.ConditionObject
                    || waitedOn instanceof AbstractQueuedLongSynchronizer.ConditionObject;
        }
    }

    /**
     * Record that the wait {@link #recordWaitStarted} returned has ended, from the finally of the
     * wait, while the thread still holds every lock it kept. Each thread {@link #blockingOn} saw
     * about to block on one of them is asked of the lock: one still queued on it now has been
     * blocked behind this wait, and is reported to the waiter's run. Asking the lock, rather than
     * judging by when the blocked thread got in, keeps out a thread that looked just before the
     * wait ended and then took the lock uncontended.
     *
     * @param wait what {@link #recordWaitStarted} returned, {@code null} included
     * @since 1.15.2
     */
    public static void recordWaitEnded(@Nullable HeldThroughWait wait) {
        if (wait == null) {
            return;
        }
        wait.ended = true;
        for (IdentityKey lock : wait.held) {
            HELD_THROUGH_WAITS.remove(lock, wait);
        }
        judge(wait, false);
    }

    /** Reports every thread {@code wait} saw about to block that its lock still has queued. */
    private static void judge(HeldThroughWait wait, boolean stillWaiting) {
        if (!wait.owner.enabled) {
            return;
        }
        long now = System.nanoTime();
        for (Blocking blocked : wait.blocking()) {
            if (queuedOn(blocked.lock().referent(), blocked.thread())) {
                wait.owner.lockedOutBehindWaits.putIfAbsent(new LockAndWait(blocked.lock(), wait.waitedOn),
                        new LockedOutBehindWait(blocked.lock(), wait.waitedOn, wait.waiter,
                                blocked.thread().getName(), (now - blocked.startNanos()) / 1_000_000L,
                                stillWaiting));
            }
        }
    }

    /**
     * {@return whether a thread of some run waits holding a lock now} The guard a woven
     * {@code lock()} checks before it computes anything for {@link #blockingOn}.
     *
     * @since 1.15.2
     */
    public static boolean anyWaitHoldsALock() {
        return !HELD_THROUGH_WAITS.isEmpty();
    }

    /**
     * {@return whether {@code thread} is queued to acquire {@code lock}, as the lock answers, or,
     * for a monitor, blocked entering it, as the JVM's lock info names it (#2099)}
     */
    private static boolean queuedOn(Object lock, Thread thread) {
        if (lock instanceof ReentrantLock reentrant) {
            return reentrant.hasQueuedThread(thread);
        }
        if (lock instanceof ReentrantReadWriteLock readWrite) {
            return readWrite.hasQueuedThread(thread);
        }
        return blockedEntering(lock, thread);
    }

    /**
     * {@return whether {@code thread} is blocked entering {@code monitor} now} A monitor has no
     * {@code hasQueuedThread}; the thread's state and the lock its {@code ThreadInfo} names, by
     * class and identity hash, stand in for it. Asked of a thread seen about to enter the monitor,
     * when the wait that holds it ends, at analysis while it still waits, and when the list of
     * such threads is full, so the cost is one {@code ThreadInfo} per such thread each time.
     *
     * <p>{@code ThreadMXBean} reports no virtual thread, the runner's default worker. One is taken
     * as blocked here when its state is {@code BLOCKED}: it registered right before its
     * {@code MONITORENTER} on this monitor, which the waiter held then and holds while it is
     * judged, so it has not got in, and a monitor it blocks on first, inside the hook, still
     * leaves it to block on this one next.
     */
    private static boolean blockedEntering(Object monitor, Thread thread) {
        if (thread.getState() != Thread.State.BLOCKED) {
            return false;
        }
        if (thread.isVirtual()) {
            return true;
        }
        try {
            java.lang.management.ThreadInfo info = Monitors.THREADS.getThreadInfo(thread.threadId());
            java.lang.management.LockInfo blocker = info == null ? null : info.getLockInfo();
            return blocker != null && blocker.getIdentityHashCode() == System.identityHashCode(monitor)
                    && blocker.getClassName().equals(monitor.getClass().getName());
        } catch (RuntimeException unavailable) { // NOPMD - no thread info (a SecurityException): not judged
            return false;
        }
    }

    /** Loaded on the first monitor judged, so a run with none never touches java.management. */
    private static final class Monitors {
        static final java.lang.management.ThreadMXBean THREADS =
                java.lang.management.ManagementFactory.getThreadMXBean();
    }

    /**
     * {@link #blockingOn} for a thread of this validator's run, which probes with its reused
     * {@link IdentityKey#lookup} key, forgotten as it leaves the run, so a woven
     * {@code synchronized} entry allocates nothing while some wait holds a lock it does not enter.
     *
     * @param lock the lock about to be acquired
     * @since 1.15.3
     */
    public void recordBlockingOn(Object lock) {
        if (HELD_THROUGH_WAITS.isEmpty() || lock == null) {
            return;
        }
        HeldThroughWait wait = HELD_THROUGH_WAITS.get(IdentityKey.lookup(lock));
        if (wait != null && !wait.ended) {
            wait.blocking(new Blocking(Thread.currentThread(), new IdentityKey(lock), System.nanoTime()));
        }
    }

    /**
     * Record that the calling thread is about to block acquiring {@code lock}, on any thread, a
     * run's or not. When a thread of some run holds {@code lock} through a wait, the waiter asks the
     * lock at the end of its wait whether this thread is still queued on it
     * ({@link #recordWaitEnded}). Costs one emptiness check while no wait holds a lock.
     *
     * @param lock the lock about to be acquired, by the identity the validator records it under
     * @since 1.15.2
     */
    public static void blockingOn(Object lock) {
        if (HELD_THROUGH_WAITS.isEmpty() || lock == null) {
            return;
        }
        // A key of its own, not IdentityKey.lookup's: that one is the thread's for the detectors'
        // record paths, and a thread of no run would keep this lock in it, never forgotten.
        IdentityKey key = new IdentityKey(lock);
        HeldThroughWait wait = HELD_THROUGH_WAITS.get(key);
        if (wait != null && !wait.ended) {
            wait.blocking(new Blocking(Thread.currentThread(), key, System.nanoTime()));
        }
    }

    /** {@return whether {@code wait} was made by a thread of this validator's run} */
    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // a validator per run, by identity
    private boolean owns(HeldThroughWait wait) {
        return wait.owner == this;
    }

    /** Every thread's records of every edge, collected for analysis. */
    private Map<LockEdge, List<EdgeRecord>> edgeRecords() {
        Map<LockEdge, List<EdgeRecord>> records = new HashMap<>();
        for (LockSequence sequence : threadLockOrders.values()) {
            synchronized (sequence) {
                for (Map.Entry<IdentityKey, Map<IdentityKey, EdgeGuards>> out : sequence.edges.entrySet()) {
                    for (EdgeGuards edge : out.getValue().values()) {
                        List<EdgeRecord> list = records.computeIfAbsent(
                                new LockEdge(out.getKey(), edge.to), k -> new ArrayList<>());
                        for (Guarded guarded : edge.guards) {
                            list.add(new EdgeRecord(sequence.threadId, sequence.helper, guarded));
                        }
                    }
                }
            }
        }
        return records;
    }

    /**
     * Validate lock ordering consistency.
     *
     * @return the findings this detector collected during the run
     */
    public LockOrderReport validateLockOrder() {
        LockOrderReport report = new LockOrderReport();
        Map<LockEdge, List<EdgeRecord>> records = edgeRecords();

        // A pair is inconsistently ordered when it was nested both ways round, by two different
        // threads holding no lock in common, which EdgeRecord.concurrentWith decides; between two
        // workers that is a verdict, and with a thread the body started a prompt. Only real nesting edges count, and a pair is two
        // lock instances, never two labels that happen to read alike.
        Set<LockEdge> reported = new HashSet<>();
        Set<IdentityKey> paired = new HashSet<>();
        for (Map.Entry<LockEdge, List<EdgeRecord>> entry : records.entrySet()) {
            LockEdge edge = entry.getKey();
            LockEdge reverse = edge.reversed();
            List<EdgeRecord> back = records.get(reverse);
            if (back != null && anyConcurrent(entry.getValue(), back)
                    && reported.add(edge) && reported.add(reverse)) {
                String a = label(edge.from());
                String b = label(edge.to());
                String first = a.compareTo(b) <= 0 ? a : b;
                String second = first.equals(a) ? b : a;
                String finding = String.format(Locale.ROOT,
                    "Lock pair {%s, %s} acquired in different orders: [%s -> %s, %s -> %s]",
                    first, second, first, second, second, first);
                if (anyConcurrent(ofWorkers(entry.getValue()), ofWorkers(back))) {
                    report.inconsistentOrderings.add(finding);
                } else {
                    report.orderingsOnStartedThreads.add(finding);
                    paired.add(edge.from());
                    paired.add(edge.to());
                }
            }
        }

        Map<LockEdge, List<EdgeRecord>> workers = new HashMap<>();
        records.forEach((edge, made) -> {
            List<EdgeRecord> ofWorkers = ofWorkers(made);
            if (!ofWorkers.isEmpty()) {
                workers.put(edge, ofWorkers);
            }
        });
        Set<IdentityKey> onWorkerCycle = deadlockCycles(workers);
        for (IdentityKey lock : onWorkerCycle) {
            report.potentialDeadlockCycles.add(label(lock));
        }
        if (workers.size() != records.size() || records.values().stream().anyMatch(LockOrderValidator::anyHelper)) {
            for (IdentityKey lock : deadlockCycles(records)) {
                // A lock of a pair just reported is on a cycle of two by definition.
                if (!onWorkerCycle.contains(lock) && !paired.contains(lock)) {
                    report.cyclesOnStartedThreads.add(label(lock));
                }
            }
        }

        // A wait still going on now, an untimed one that hangs or a helper's that outlives the run,
        // is judged here, since it has no end to be judged at, and leaves the shared map with it.
        for (HeldThroughWait wait : HELD_THROUGH_WAITS.values()) {
            if (owns(wait)) {
                judge(wait, true);
            }
        }
        HELD_THROUGH_WAITS.values().removeIf(this::owns);
        for (LockedOutBehindWait lockedOut : lockedOutBehindWaits.values()) {
            String lock = label(lockedOut.lock());
            report.locksHeldThroughWaits.add(String.format(Locale.ROOT,
                    "%s was held by thread '%s' through a wait on %s, and thread '%s' %s: a thread "
                            + "that must take %s before it can signal the waiter cannot get it while the "
                            + "wait lasts, so a timed wait runs out and an untimed one never returns",
                    lock, lockedOut.waiter(), lockedOut.waitedOn(), lockedOut.blocked(),
                    lockedOut.stillWaiting()
                            ? "had been blocked on it for " + lockedOut.blockedMillis()
                                    + " ms when the run was analysed, the wait still going on"
                            : "blocked on it for " + lockedOut.blockedMillis() + " ms until that wait ended",
                    lock));
        }

        if (report.hasIssues()) {
            // Stated here, never read back from the text, which holds names and messages of the test (#2259).
            IssueSeverity severity = IssueSeverity.CRITICAL;
            for (String finding : report.inconsistentOrderings) {
                report.structuredViolations.add(new Violation("LockOrderValidator", severity,
                        finding, List.of(), Map.of(), Instant.now()));
            }
            for (String finding : report.potentialDeadlockCycles) {
                report.structuredViolations.add(new Violation("LockOrderValidator", severity,
                        finding, List.of(), Map.of(), Instant.now()));
            }
            for (String finding : report.promptsOnStartedThreads()) {
                report.structuredViolations.add(new Violation("LockOrderValidator", IssueSeverity.HIGH,
                        finding, List.of(), Map.of(), Instant.now()));
            }
            for (String finding : report.locksHeldThroughWaits) {
                report.structuredViolations.add(new Violation("LockOrderValidator", IssueSeverity.HIGH,
                        finding, List.of(), Map.of(), Instant.now()));
            }
            report.severity = severity;
        }
        return DetectorFailurePolicy.checkedReport(this, report);
    }

    private static List<EdgeRecord> ofWorkers(List<EdgeRecord> records) {
        return anyHelper(records) ? records.stream().filter(record -> !record.helper).toList() : records;
    }

    private static boolean anyHelper(List<EdgeRecord> records) {
        for (EdgeRecord record : records) {
            if (record.helper) {
                return true;
            }
        }
        return false;
    }

    private static boolean anyConcurrent(List<EdgeRecord> forward, List<EdgeRecord> back) {
        for (EdgeRecord one : forward) {
            for (EdgeRecord other : back) {
                if (one.concurrentWith(other)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * {@return every lock on a cycle whose edges could all be in progress at once}: each made by a
     * different thread, under guard sets no two of which share a lock.
     */
    private static Set<IdentityKey> deadlockCycles(Map<LockEdge, List<EdgeRecord>> records) {
        Map<IdentityKey, List<LockEdge>> graph = new HashMap<>();
        for (LockEdge edge : records.keySet()) {
            graph.computeIfAbsent(edge.from(), k -> new ArrayList<>()).add(edge);
        }
        Set<IdentityKey> onCycle = new HashSet<>();
        int[] budget = {CYCLE_SEARCH_BUDGET};
        List<IdentityKey> path = new ArrayList<>();
        List<EdgeRecord> taken = new ArrayList<>();
        for (IdentityKey start : graph.keySet()) {
            if (onCycle.contains(start)) {
                continue;
            }
            path.add(start);
            searchCycle(start, start, graph, records, path, taken, onCycle, budget);
            path.clear();
            taken.clear();
        }
        return onCycle;
    }

    @SuppressWarnings("checkstyle:ParameterNumber") // the search state, kept off the heap per step
    private static boolean searchCycle(IdentityKey start, IdentityKey node,
                                       Map<IdentityKey, List<LockEdge>> graph,
                                       Map<LockEdge, List<EdgeRecord>> records,
                                       List<IdentityKey> path, List<EdgeRecord> taken,
                                       Set<IdentityKey> onCycle, int[] budget) {
        for (LockEdge edge : graph.getOrDefault(node, List.of())) {
            IdentityKey to = edge.to();
            boolean closes = to.equals(start);
            if (!closes && (path.contains(to) || path.size() >= MAX_CYCLE_LENGTH)) {
                continue;
            }
            for (EdgeRecord record : records.getOrDefault(edge, List.of())) {
                budget[0]--;
                if (budget[0] < 0) {
                    return false;
                }
                if (!concurrentWithAll(record, taken)) {
                    continue;
                }
                if (closes) {
                    onCycle.addAll(path);
                    return true;
                }
                path.add(to);
                taken.add(record);
                boolean found = searchCycle(start, to, graph, records, path, taken, onCycle, budget);
                path.remove(path.size() - 1);
                taken.remove(taken.size() - 1);
                if (found) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean concurrentWithAll(EdgeRecord record, List<EdgeRecord> taken) {
        for (EdgeRecord other : taken) {
            if (!record.concurrentWith(other)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Clears recorded the observation so this instance can be reused for the next run.
     */
    public void reset() {
        threadLockOrders.clear();
        labels.clear();
        HELD_THROUGH_WAITS.values().removeIf(this::owns);
        lockedOutBehindWaits.clear();
    }
    /**
     * Disable.
     */
    public void disable() {
        enabled = false;
    }
    /**
     * Enable.
     */
    public void enable() {
        enabled = true;
    }
    
    public static class LockOrderReport implements GradedFindings {
        /** Lock pairs acquired in one order by one thread and the reverse by another. */
        public final Set<String> inconsistentOrderings = new HashSet<>();
        /** The findings as Violations, at the severity this detector states. */
        public final List<Violation> structuredViolations = new ArrayList<>();
        /** Cycles in the observed lock-acquisition graph. */
        public final Set<String> potentialDeadlockCycles = new HashSet<>();
        /**
         * Locks a thread held through a wait while another thread blocked on them until the wait
         * ended (#1972): a wait cycle when the blocked thread is the one that would signal.
         *
         * @since 1.15.2
         */
        public final Set<String> locksHeldThroughWaits = new HashSet<>();
        /**
         * Lock pairs taken both ways round where one of the two threads was started by the body, or ran
         * a task it submitted, and nothing the agent saw keeps the two apart.
         *
         * @since 1.17.0
         */
        public final Set<String> orderingsOnStartedThreads = new HashSet<>();
        /**
         * Locks on a longer cycle that needs such a thread.
         *
         * @since 1.17.0
         */
        public final Set<String> cyclesOnStartedThreads = new HashSet<>();
        /** The severity this detector states, for {@link #grades()}. */
        IssueSeverity severity = IssueSeverity.CRITICAL;

        /**
         * {@return whether there are issues}
         */
        public boolean hasIssues() {
            return !inconsistentOrderings.isEmpty() || !potentialDeadlockCycles.isEmpty()
                    || !locksHeldThroughWaits.isEmpty() || !orderingsOnStartedThreads.isEmpty()
                    || !cyclesOnStartedThreads.isEmpty();
        }

        /** The findings that need a thread the body started, each as one line. */
        private List<String> promptsOnStartedThreads() {
            List<String> out = new ArrayList<>();
            for (String ordering : orderingsOnStartedThreads) {
                out.add(ordering + ", by a thread the body started or a task it submitted");
            }
            for (String cycle : cyclesOnStartedThreads) {
                out.add(cycle + " is on a cycle of nested locks that a thread the body started or a task it"
                        + " submitted takes part in");
            }
            return out;
        }

        /**
         * {@inheritDoc}
         *
         * <p>An inversion or a cycle between workers is a verdict: edges observed on threads whose
         * guards could not keep them apart. One that needs a thread the body started is a prompt:
         * such threads hand work over in ways the agent does not always see. A lock held through a wait is a prompt: the blocking was observed, but
         * whether the blocked thread was the one that would have signalled the waiter, which makes
         * it a cycle, is not (#1972).
         */
        @Override
        public List<GradedFindings.Grade> grades() {
            List<GradedFindings.Grade> out = new ArrayList<>();
            for (String finding : inconsistentOrderings) {
                out.add(new GradedFindings.Grade(severity, TrustTier.VERDICT, finding, DetectorTrust.Evidence.OBSERVED));
            }
            for (String finding : potentialDeadlockCycles) {
                out.add(new GradedFindings.Grade(severity, TrustTier.VERDICT, finding, DetectorTrust.Evidence.OBSERVED));
            }
            for (String finding : promptsOnStartedThreads()) {
                out.add(new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.PROMPT, finding,
                        DetectorTrust.Evidence.OBSERVED));
            }
            for (String finding : locksHeldThroughWaits) {
                // HIGH, not the CRITICAL of an inversion: a stall the lock confirmed, a deadlock only
                // when the blocked thread is the signaller, which is not observed.
                out.add(new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.PROMPT, finding,
                        DetectorTrust.Evidence.OBSERVED));
            }
            return out;
        }
        
        @Override
        public String toString() {
            if (!hasIssues()) {
                return "No lock ordering violations detected.";
            }
            
            StringBuilder sb = new StringBuilder();
            sb.append("LOCK ORDERING VIOLATIONS DETECTED:\n");
            
            if (!inconsistentOrderings.isEmpty()) {
                sb.append("\nInconsistent lock acquisition orders:\n");
                for (String ordering : inconsistentOrderings) {
                    sb.append("  - ").append(ordering).append("\n");
                }
                sb.append("\nFix: Establish global lock ordering and enforce it everywhere\n");
            }
            
            if (!potentialDeadlockCycles.isEmpty()) {
                sb.append("\nPotential deadlock cycles in lock graph:\n");
                for (String cycle : potentialDeadlockCycles) {
                    sb.append("  - ").append(cycle).append("\n");
                }
                sb.append("\nFix: Restructure lock acquisition to prevent cycles\n");
            }

            if (!orderingsOnStartedThreads.isEmpty() || !cyclesOnStartedThreads.isEmpty()) {
                sb.append("\nTaken in opposite orders on a thread the body started:\n");
                for (String finding : promptsOnStartedThreads()) {
                    sb.append("  - ").append(finding).append("\n");
                }
                sb.append("""

                        Nothing the agent saw keeps these apart. It sees starts, joins, latches and results,
                        not every hand-off: a flag read under a lock, a wait or a Condition is not seen, nor
                        a volatile flag without fields=true. If one of those does, the order is safe.
                        Fix: Take the locks in one order on every thread
                        """);
            }

            if (!locksHeldThroughWaits.isEmpty()) {
                sb.append("\nLocks held through a wait that another thread blocked on:\n");
                for (String held : locksHeldThroughWaits) {
                    sb.append("  - ").append(held).append("\n");
                }
                sb.append("\nFix: Release the lock before waiting, or wait on a condition of that same lock\n");
            }
            
            return sb.toString();
        }
    }
}
