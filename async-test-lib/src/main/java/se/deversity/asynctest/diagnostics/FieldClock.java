package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.HappensBefore.Stamp;
import se.deversity.asynctest.diagnostics.HappensBefore.ThreadClock;

import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

/**
 * The clock of one volatile field of one object: what its writes published, with the value
 * each write stored, so a read takes what the write it saw published (#742).
 */
final class FieldClock extends LockWord {

    private static final AtomicReferenceFieldUpdater<FieldClock, FieldRelease> LATEST =
            AtomicReferenceFieldUpdater.newUpdater(FieldClock.class, FieldRelease.class, "latest");

    private static final AtomicReferenceFieldUpdater<FieldClock, Swappers> SWAPPERS =
            AtomicReferenceFieldUpdater.newUpdater(FieldClock.class, Swappers.class, "swappers");

    private static final AtomicReferenceFieldUpdater<FieldClock, LeftWindow> LEFT =
            AtomicReferenceFieldUpdater.newUpdater(FieldClock.class, LeftWindow.class, "left");

    private static final AtomicReferenceFieldUpdater<FieldClock, AgedReleases> AGED =
            AtomicReferenceFieldUpdater.newUpdater(FieldClock.class, AgedReleases.class, "aged");

    final SyncClock owner;

    final String field;

    /** {@link HappensBefore#simpleNameHash} of {@link #field}, to reject a lookup without comparing names. */
    final int nameHash;

    /** The field its object had seen before this one, or {@code null}. */
    final @Nullable FieldClock next;

    /** The last release of the field, {@code null} before the first; replaced, never mutated. */
    private volatile @Nullable FieldRelease latest;

    /** The threads swapping into the field right now; {@code null} until the first swap. */
    private volatile @Nullable Swappers swappers;

    /**
     * Whether a lock's guarded hand-off releases to this field ({@link
     * HappensBefore#releaseGuarded}); set once, never cleared.
     */
    volatile boolean guarded;

    /**
     * For a guarded field, the last release of each object that has left the window, by the
     * object; {@code null} until the first leaves (#1753).
     */
    private volatile @Nullable AgedReleases aged;

    /**
     * For a swapped reference slot, the releases that last left the window; {@code null} until
     * the first leaves (#1331). For a number, {@code null} until a reader misses one.
     */
    private volatile @Nullable LeftWindow left;

    FieldClock(SyncClock owner, String field, @Nullable FieldClock next) {
        this.owner = owner;
        this.field = field;
        this.nameHash = HappensBefore.simpleNameHash(field);
        this.next = next;
    }

    /**
     * Merges {@code mine} into what the field published, as the release of a write of
     * {@code value}, or of the object {@code stored} when {@code reference}. Lock-free, for
     * the reason {@link SyncClock#field} gives.
     */
    @Nullable FieldRelease release(Stamp mine, long value, boolean known, @Nullable Object stored,
                              boolean reference, boolean attempted) {
        for (;;) {
            FieldRelease seen = latest;
            FieldRelease next = seen == null
                    ? new FieldRelease(mine, value, known, stored, reference, attempted, null)
                    : seen.then(mine, value, known, stored, reference, attempted);
            if (next == seen) { // NOPMD CompareObjectsWithEquals - then returns its receiver when nothing changed
                return null;
            }
            if (LATEST.compareAndSet(this, seen, next)) {
                next.leaveOutRepeats();
                FieldRelease dropped = next.trim(kept());
                // A guarded field's take, and a swapped slot's late read (#1331), look for an
                // object's release after it left the window.
                if (dropped != null && (guarded || swappers != null || left != null)) {
                    ageFrom(dropped, kept());
                }
                return next;
            }
        }
    }

    /**
     * Puts the field back to the release before {@code installed} while {@code installed} is
     * still its latest, for {@link HappensBefore#withdrawVolatile} (#1316). A release made
     * since has folded {@code installed} into its own clock, and nothing is withdrawn then. Nor is
     * the last one kept, when more attempts were lost at once than the field keeps releases: it carries what was
     * released before it, and what is in the field came with one of those.
     */
    void withdraw(FieldRelease installed) {
        FieldRelease before = installed.previous;
        if (before != null || !installed.cut) {
            LATEST.compareAndSet(this, installed, before);
        }
    }

    /** {@return whether {@code release} is the field's last} */
    @SuppressWarnings("ReferenceEquality") // the very release
    boolean isLatest(FieldRelease release) {
        return latest == release; // NOPMD CompareObjectsWithEquals - identity is the point
    }

    /** {@return whether another number was released between the 0 that a lock's taker swapped and its 1, the latest release} */
    boolean wasCountedOn() {
        FieldRelease taken = latest;
        FieldRelease before = taken == null ? null : taken.previous;
        return before != null && before.known && !before.isAFlag();
    }

    /** {@return what the 0 published that a lock's taker has just swapped, {@code null} for nothing} */
    @Nullable Stamp publishedByZero() {
        FieldRelease last = latest;
        Stamp zero = last == null ? null : last.publishedBy(0L, null, false, FieldRelease.KEPT);
        return zero != null || last == null ? zero : last.stamp;
    }

    /** {@return the table of threads swapping into the field, created on first use} */
    Swappers swappers(boolean ofPrimitives) {
        Swappers table = swappers;
        if (table != null) {
            return table;
        }
        Swappers created = new Swappers(ofPrimitives);
        if (SWAPPERS.compareAndSet(this, null, created)) {
            return created;
        }
        // Lost the race to create it: one table per field, the winner's.
        Swappers theirs = swappers;
        return theirs == null ? created : theirs;
    }

    /**
     * Waits for every announced swap of {@code value}, with {@code stamp}, into the field to end, for at most
     * {@link Swappers#WAIT_NANOS} in all. {@return the clock of a thread whose swap was still
     * announced when the wait ran out, {@code null} when every swap ended}
     *
     * <p>A swap lasts a store and a release, so the wait is a few spins unless the swapping
     * thread lost its processor in between, which is what the bound is for (#1328). The clock
     * is read before the announcement is checked once more, so it is one the thread had while
     * it was announced: no later than the release it has yet to make (#1334).
     *
     * <p>Only for the attempt under way: a thread that tries again and again, and fails, does not hold up
     * whoever reads the value it would store. A hook reads what its own swap will find before it announces, so
     * two threads never wait for each other.
     */
    @Nullable Stamp awaitSwapOf(Object value, long bits, ThreadClock me) {
        return awaitSwapOf(value, bits, me, false);
    }

    /**
     * The same, for one that takes a lock when {@code isLock}: a holder that is letting go of it by its swap is waited for
     * too, so that what it published is there, but the taker does not come after that one ({@link LockWord}).
     */
    // ReferenceEquality: the object read, and the thread that announced it. ThreadPriorityCheck:
    // the yield is a bounded spin's back-off, and nothing relies on the scheduler honouring it.
    @SuppressWarnings({"ReferenceEquality", "ThreadPriorityCheck"})
    @Nullable Stamp awaitSwapOf(Object value, long bits, ThreadClock me, boolean isLock) {
        Swappers table = swappers;
        if (table == null) {
            return null;
        }
        long deadline = 0L;
        for (Swappers link = table; link != null; link = link.overflow) {
            for (int i = 0; i < Swappers.SIZE; i++) {
                ThreadClock swapper = link.get(i);
                if (swapper == null || swapper == me) { // NOPMD CompareObjectsWithEquals - identity is the point
                    continue;
                }
                int attempt = swapper.swaps;
                int spins = 0;
                while (swapper.isSwapping(attempt, value, bits) && link.get(i) == swapper) { // NOPMD CompareObjectsWithEquals - identity is the point
                    spins++;
                    if (spins < Swappers.SPINS) {
                        Thread.onSpinWait();
                        continue;
                    }
                    if (deadline == 0L) {
                        deadline = System.nanoTime() + Swappers.WAIT_NANOS;
                    } else if (System.nanoTime() - deadline > 0L) {
                        Stamp announced = swapper.current;
                        boolean other = releasedAfter(swapper.swappingAfter, value, bits);
                        if (!other) {
                            swapper.overrun = attempt; // before this thread does anything that it might take for the past
                        }
                        return swapper.isSwapping(attempt, value, bits) && link.get(i) == swapper // NOPMD CompareObjectsWithEquals - identity is the point
                                && !other && !(isLock && isHeldBy(swapper.thread)) ? announced : null;
                    }
                    Thread.yield();
                }
            }
        }
        return null;
    }

    /**
     * {@return whether a store of what is announced as {@code value} and {@code bits} was released after
     * {@code before}} A swap is announced once its thread has seen the slot hold something else, so whoever reads
     * the value afterwards reads the announced store, unless another one of the same value came in between.
     */
    @SuppressWarnings("ReferenceEquality") // the very release
    private boolean releasedAfter(@Nullable FieldRelease before, Object value, long bits) {
        boolean reference = value != HappensBefore.PRIMITIVE; // NOPMD CompareObjectsWithEquals - identity is the point
        Object stored = !reference || value == HappensBefore.NO_REFERENCE ? null : value; // NOPMD CompareObjectsWithEquals - identity is the point
        long released = reference ? HappensBefore.pair(stored, (int) bits) : bits;
        FieldRelease first = latest;
        FieldRelease until = before == null ? null : before.keptIn(first);
        for (FieldRelease release = first; release != null && release != until; release = release.previous) { // NOPMD CompareObjectsWithEquals - identity is the point
            if (release.matches(released, stored, reference)) {
                return true;
            }
        }
        return false;
    }

    /** {@return whether a thread other than {@code me} announces a swap of {@code value} into the field} */
    boolean isBeingSwappedIn(Object value, long bits, ThreadClock me) {
        Swappers table = swappers;
        return table != null && table.anyOf(value, bits, me);
    }

    /**
     * Keeps {@code dropped}, a release that just left the window, and any older one a trim
     * racing this one left linked behind it, oldest first, at most {@code depth} of them. Two
     * releases trimming at once can each cut one link, and the one whose walk meets the
     * other's cut returns nothing, so the release past that cut is kept only by this walk
     * (#1331).
     */
    private void ageFrom(FieldRelease dropped, int depth) {
        FieldRelease older = dropped.previous;
        if (older != null && depth > 1) {
            ageFrom(older, depth - 1);
        }
        age(dropped);
    }

    /**
     * Keeps {@code dropped}, a release that just left the window. A guarded field keeps it
     * under the object it stored, so a take of that object under the lock still finds it
     * (#1753): an object stored under a lock is the one a later take under it returns,
     * however many other objects the lock saw in between, unlike a volatile read, which
     * returns the latest value. A swapped reference slot keeps its last
     * {@value LeftWindow#SIZE} in a ring (#1331): a read returned the latest value, but on a
     * busy slot more swaps than the window holds can complete before its lookup.
     */
    private void age(FieldRelease dropped) {
        LeftWindow numbers = left;
        if (!dropped.reference && dropped.known && numbers != null) {
            numbers.add(dropped); // which a reader that came too late asked for
        }
        Object stored = dropped.reference ? dropped.get() : null;
        if (stored == null) {
            return;
        }
        if (guarded) {
            AgedReleases table = aged;
            if (table == null) {
                AGED.compareAndSet(this, null, new AgedReleases());
                table = aged;
            }
            if (table != null) {
                table.put(stored, dropped);
            }
        }
        if (swappers != null) {
            LeftWindow ring = left;
            if (ring == null) {
                LEFT.compareAndSet(this, null, new LeftWindow());
                ring = left;
            }
            if (ring != null) {
                ring.add(dropped);
            }
        }
    }

    /**
     * {@return what the latest release that stored {@code read}, as {@code value}, published
     * among the swapped slot's releases that last left the window; {@code null} for none}
     */
    @Nullable Stamp leftPublishedBy(long value, Object read) {
        LeftWindow ring = left;
        return ring == null ? null : ring.publishedBy(value, read, true);
    }

    /**
     * {@return what the store of the number {@code value} published, which is none of the latest releases}
     *
     * @param before what {@link HappensBefore#releasedSoFar} said when the reader had yet to read, {@code null} when it did not look
     */
    @Nullable Stamp publishedEarlierBy(long value, @Nullable Object before) {
        FieldRelease newest = latest;
        FieldRelease oldest = newest == null ? null : newest.oldest(FieldRelease.KEPT);
        if (oldest == null || (oldest.previous == null && !oldest.cut)) {
            return null; // every release there was is among the latest, and no thread is about to cut some off
        }
        Stamp published = before instanceof FieldRelease earlier
                ? earlier.publishedBy(value, null, false, FieldRelease.KEPT) : null;
        LeftWindow ring = left;
        if (published == null && ring != null) {
            published = ring.publishedBy(value, null, false);
        }
        if (published == null && ring == null) {
            LEFT.compareAndSet(this, null, new LeftWindow());
        }
        return published != null ? published : oldestSince(before, value == 0L);
    }

    /**
     * {@return what the oldest release still kept published, when none is that there was at {@code before}; {@code null}
     * otherwise} A reader that finds that, and not what it read, came after one of those that are gone, and the oldest takes in
     * what they had published. That may be more than it read, so it is for a reader that finds nothing better.
     *
     * @param before what {@link HappensBefore#releasedSoFar} said when the reader had yet to read, {@code null} when it did not look
     * @param unset  whether it read what a slot holds that nothing was stored in
     */
    @Nullable Stamp oldestSince(@Nullable Object before, boolean unset) {
        FieldRelease newest = latest;
        return before == null || newest == null ? null : newest.oldestSince(before, unset, kept());
    }

    /**
     * {@return what the last release that stored {@code read}, as {@code value}, published
     * once it left the window; {@code null} for none}
     */
    @Nullable Stamp agedPublishedBy(long value, Object read) {
        AgedReleases table = aged;
        FieldRelease release = table == null ? null : table.get(read, value);
        return release != null && release.refersTo(read)
                ? release.stamp : null;
    }

    /** {@return how many releases the field keeps: more once a reference has been swapped into it (#1328)} */
    private int kept() {
        Swappers table = swappers;
        return table == null || table.ofPrimitives ? FieldRelease.KEPT : FieldRelease.KEPT_SWAPPED;
    }

    /** {@return the field's last release, {@code null} before the first} */
    @Nullable FieldRelease latest() {
        return latest;
    }

    /** {@return everything the field's writes published, {@code null} before the first} */
    @Override
    @Nullable Stamp published() {
        FieldRelease release = latest;
        return release == null ? null : release.stamp;
    }

    /**
     * {@return what the write that stored {@code value} published, or the object
     * {@code read} when {@code byReference}; {@code null} for none}
     */
    @Nullable Stamp publishedBy(long value, @Nullable Object read, boolean byReference) {
        FieldRelease release = latest;
        return release == null ? null : release.publishedBy(value, read, byReference, kept());
    }

    /** {@return whether this is the clock of {@code object}'s field {@code name}} */
    boolean is(Object object, String name) {
        return belongsTo(object) && HappensBefore.sameField(field, name);
    }

    /** {@return whether this clock is of a field of {@code object}, compared by identity} */
    @SuppressWarnings("ReferenceEquality") // identity is the point
    boolean belongsTo(Object object) {
        return owner.key.get() == object; // NOPMD CompareObjectsWithEquals - identity is the point
    }
}
