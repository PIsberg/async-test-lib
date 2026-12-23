package se.deversity.asynctest.diagnostics;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.AbstractQueuedLongSynchronizer;
import java.util.concurrent.locks.AbstractQueuedSynchronizer;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import org.jspecify.annotations.Nullable;

/**
 * What {@link LockOrderValidator} records of each thread: the locks it holds, the locks it took while
 * holding others, and under which guards and when it did.
 */
final class LockNestings {

    private LockNestings() {
    }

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

    private static final Guard NO_GUARD = new Guard(new IdentityKey[0], new boolean[0]);

    /** Stands for the guard sets past {@link #MAX_GUARDS_PER_EDGE}: excludes nothing, for a worker's edge. */
    private static final Guard NOT_KEPT = new Guard(new IdentityKey[0], new boolean[0]);

    /**
     * The locks a thread held, besides the two of an edge, while it made that edge: the Goodlock
     * guard set. Two edges made under guards that exclude each other cannot be in progress at once,
     * because one thread must leave its guard before the other can enter. A lock both guards hold
     * shared, a read lock, excludes nothing: two readers hold it at once (#1496).
     */
    static final class Guard {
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
    record LockEdge(IdentityKey from, IdentityKey to) {
        LockEdge reversed() {
            return new LockEdge(to, from);
        }
    }

    /** One thread's record of one edge: which thread made it, holding what else, and when. */
    static final class EdgeRecord {
        final long threadId;
        /** Whether the thread works for the run without being one of its workers. */
        final boolean helper;
        final Guard guard;
        final @Nullable CarriedLocks carried;
        private final HappensBefore.Stamp[] stamps;
        private final int[] rounds;
        private final SignalHandOffs signals;

        EdgeRecord(long threadId, boolean helper, Guarded guarded, SignalHandOffs signals) {
            this.signals = signals;
            this.threadId = threadId;
            this.helper = helper;
            this.guard = guarded.guard;
            this.carried = guarded.carried;
            this.stamps = Arrays.copyOf(guarded.stamps, guarded.kept());
            this.rounds = Arrays.copyOf(guarded.rounds, guarded.kept());
        }

        /** Whether this edge and {@code other} could be in progress at once. */
        boolean concurrentWith(EdgeRecord other) {
            return threadId != other.threadId && !guard.excludes(other.guard)
                    && ((!helper && !other.helper)
                        || (!keepsOut(carried, other) && !keepsOut(other.carried, this) && unorderedWith(other)));
        }

        private static boolean keepsOut(@Nullable CarriedLocks carried, EdgeRecord other) {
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
                            && !HappensBefore.ordered(other.threadId, other.stamps[j], threadId, stamps[i])
                            && !signals.ordered(threadId, stamps[i], other.stamps[j], rounds[i])
                            && !signals.ordered(other.threadId, other.stamps[j], stamps[i], rounds[i])) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    /** A guard set one thread made one edge under, and the last moments it did. */
    static final class Guarded {
        final Guard guard;
        final @Nullable CarriedLocks carried;
        /** The thread's clock at each moment, and the round, at the same index. */
        private HappensBefore.Stamp[] stamps;
        private int[] rounds;
        /** How many distinct moments were seen; past {@link #MAX_MOMENTS} each replaces the oldest. */
        private int seen;

        Guarded(Guard guard, @Nullable CarriedLocks carried, HappensBefore.Stamp stamp, int round) {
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
                stamps = Arrays.copyOf(stamps, next * 2);
                rounds = Arrays.copyOf(rounds, next * 2);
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
    static final class EdgeGuards {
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
    static final class LockSequence {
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
        @Nullable CarriedLocks carried;
        /** Locks this thread holds right now, oldest first. The only sound basis for an edge. */
        Object[] heldLocks = new Object[8];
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
        int size;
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
        @Nullable CarriedLocks handOver(@Nullable CarriedLocks carried) {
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
            return new CarriedLocks(locks, modes, holders);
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

        void acquire(Object lock, boolean blocking, boolean unseenExit, boolean sharedHold, int round,
                     SignalHandOffs signals) {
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
            for (int held = 0; signals.any() && held < size; held++) {
                signals.holding(heldLocks[held], round); // before the edges: they come after what was signalled
            }
            IdentityKey key = null;
            if (blocking) {
                // Every lock still held is nested by the one we are taking now: "while holding
                // `held`, this thread wants `lock`", the relation that deadlocks when another
                // thread does the reverse. Locks already released impose no ordering.
                for (int held = 0; held < size; held++) {
                    if (!helper || answers(heldLocks[held])) {
                        key = recordEdge(held, lock, key, round);
                        if (helper) {
                            signals.helperNested();
                        }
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
                if (isGuardNow(guards.get(i).guard, skip) && CarriedLocks.same(guards.get(i).carried, carried)) {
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
                heldLocks = Arrays.copyOf(heldLocks, grown);
                heldKeys = Arrays.copyOf(heldKeys, grown);
                holdCounts = Arrays.copyOf(holdCounts, grown);
                confirm = Arrays.copyOf(confirm, grown);
                shared = Arrays.copyOf(shared, grown);
                exclusiveCounts = Arrays.copyOf(exclusiveCounts, grown);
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
    static int indexOfReferent(IdentityKey[] keys, Object lock) {
        for (int i = 0; i < keys.length; i++) {
            if (keys[i].referent() == lock) {
                return i;
            }
        }
        return -1;
    }
}
