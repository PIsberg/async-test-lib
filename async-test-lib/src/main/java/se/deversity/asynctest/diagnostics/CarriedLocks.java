package se.deversity.asynctest.diagnostics;

import java.util.Arrays;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

/**
 * The locks held by the thread that handed work over, and by the one that had handed work to it,
 * at that moment: while such a thread waits for the work, as {@code pool.submit(task).get()} under a
 * lock does, its lock keeps out other holders for the work as well. It does not keep apart what one
 * holder handed over, nor the work from the holder itself. Once the holder has given a lock back
 * it guards nothing, unless the holder has taken it again meanwhile, which can
 * hide an inversion. Opaque outside this package; the agent's hooks carry it.
 *
 * @since 1.17.0
 */
@API(status = Status.INTERNAL, since = "1.17.0")
public final class CarriedLocks {
    final IdentityKey[] locks;
    final boolean[] shared;
    /** The thread that held the lock at the same index. */
    final long[] holders;

    CarriedLocks(IdentityKey[] locks, boolean[] shared, long[] holders) {
        this.locks = locks;
        this.shared = shared;
        this.holders = holders;
    }

    /**
     * {@return the locks of both, {@code null} when neither has any} Each hold is there once: work that hands
     * over work, which hands over work, names the same ones again every time.
     */
    static @Nullable CarriedLocks both(@Nullable CarriedLocks one, @Nullable CarriedLocks other) {
        if (one == null || other == null) {
            return one == null ? other : one;
        }
        int kept = one.locks.length;
        IdentityKey[] locks = Arrays.copyOf(one.locks, kept + other.locks.length);
        boolean[] shared = Arrays.copyOf(one.shared, locks.length);
        long[] holders = Arrays.copyOf(one.holders, locks.length);
        for (int i = 0; i < other.locks.length; i++) {
            if (!one.names(other.locks[i].referent(), other.holders[i], other.shared[i])) {
                locks[kept] = other.locks[i];
                shared[kept] = other.shared[i];
                holders[kept] = other.holders[i];
                kept++;
            }
        }
        return kept == one.locks.length ? one : new CarriedLocks(Arrays.copyOf(locks, kept),
                Arrays.copyOf(shared, kept), Arrays.copyOf(holders, kept));
    }

    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // locks are told apart by identity
    private boolean names(@Nullable Object lock, long holder, boolean sharedThere) {
        for (int i = 0; i < locks.length; i++) {
            if (holders[i] == holder && shared[i] == sharedThere && locks[i].referent() == lock) {
                return true;
            }
        }
        return false;
    }

    /** {@return whether both name the same holds} A new one is made at each hand-off. */
    static boolean same(@Nullable CarriedLocks one, @Nullable CarriedLocks other) {
        if (one == null || other == null) {
            return one == null && other == null;
        }
        if (!Arrays.equals(one.holders, other.holders)
                || !Arrays.equals(one.shared, other.shared)) {
            return false;
        }
        for (int i = 0; i < one.locks.length; i++) {
            if (LockNestings.indexOfReferent(new IdentityKey[] {one.locks[i]}, other.locks[i].referent()) < 0) {
                return false;
            }
        }
        return true;
    }

    /** {@return whether a lock carried here keeps {@code other} out} */
    boolean excludes(LockNestings.EdgeRecord other) {
        for (int i = 0; i < locks.length; i++) {
            int there = LockNestings.indexOfReferent(other.guard.locks, locks[i].referent());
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
        int here = LockNestings.indexOfReferent(locks, lock);
        return here >= 0 && holders[here] != holder && !(shared[here] && sharedThere);
    }
}
