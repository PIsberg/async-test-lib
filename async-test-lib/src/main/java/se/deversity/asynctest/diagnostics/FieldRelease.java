package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.diagnostics.HappensBefore.Stamp;
import org.jspecify.annotations.Nullable;

import java.lang.ref.WeakReference;

/**
 * One release of a volatile field: everything published up to and including the write of
 * {@code value}, linked to the releases before it, the latest {@value #KEPT} of them kept, or
 * {@value #KEPT_SWAPPED} for a reference slot that has been swapped (#1328).
 *
 * <p>More than one, because a release precedes its write: between a later writer's release
 * and its store, a read still returns the earlier value, and must take the earlier release.
 * With two kept, two later writers in that window at once left a read of the earlier value
 * nothing to take, which reported the read's later accesses as racing that write (#813).
 *
 * <p>The value is a primitive's bits or a reference's identity hash. A reference is also held
 * by this record, weakly, as the {@link WeakReference} it is, so a read is matched to the
 * object it returned and not to another object sharing its hash (#813), with no allocation
 * beyond the record a release makes anyway and without keeping alive anything the program
 * stored. A stored object that has been collected cannot be the object a read holds. Immutable
 * but for {@link #previous}, which is only ever cleared, or moved past releases that say nothing more.
 */
final class FieldRelease extends WeakReference<Object> {

    /** How many releases of a field a read looks back over, the latest included. */
    static final int KEPT = 4;

    /**
     * How many a reference slot that has been swapped keeps (#1328). A swap is released after
     * its store, so the releases a late reader has to look past are not pending writers, of
     * which there are few, but completed swaps, of which a busy slot makes many between a
     * read and the lookup that follows it. Measured on a six-thread lock-free stack with every
     * detector on: with 4 kept, 17 reads in 59,139 found their value's release gone (six
     * runs); with 8, 5 in 74,129 and with 16, none in 73,878 (eight runs each). A field
     * written that often
     * keeps 1,289 to 1,743 bytes at 16 where it keeps 426 to 576 at 4, which is why a field
     * nobody swaps stays at {@link #KEPT}.
     */
    static final int KEPT_SWAPPED = 16;

    /** Everything the field's releases published, up to and including this one. */
    final Stamp stamp;

    /** The value this release's write stores, when {@link #known}: bits, or an identity hash. */
    final long value;

    /** Whether the writer said what it stores; a release that did not matches every read. */
    final boolean known;

    /** Whether the value is an object, which this record then refers to weakly. */
    final boolean reference;

    /** Whether the store may not come about, and this release then be withdrawn ({@link HappensBefore#releaseAttempted}). */
    final boolean attempted;

    /**
     * The release before this one; {@code null} for none, and cleared once
     * as many later releases follow it as the field keeps, so it keeps at most that many. A read
     * racing the clearing sees the link or {@code null}, and either is a release it may take
     * or none. Otherwise it is written only by {@link #leaveOutRepeats}.
     */
    @Nullable FieldRelease previous;

    /** Whether {@link #trim} cleared {@link #previous}, so there were releases before this one. */
    boolean cut;

    FieldRelease(Stamp stamp, long value, boolean known, @Nullable Object stored, boolean reference, boolean attempted,
            @Nullable FieldRelease previous) {
        super(reference ? stored : null);
        this.stamp = stamp;
        this.value = value;
        this.known = known;
        this.reference = reference;
        this.attempted = attempted;
        this.previous = previous;
    }

    /**
     * {@return the release that follows this one when a thread with clock {@code mine} writes
     * {@code nextValue}, the object {@code nextStored} when {@code nextReference}; this very
     * release when that changes nothing, and it cannot be withdrawn}
     */
    FieldRelease then(Stamp mine, long nextValue, boolean nextKnown, @Nullable Object nextStored,
                 boolean nextReference, boolean nextAttempted) {
        Stamp merged = stamp.join(mine, HappensBefore.NO_OWNER);
        if (!attempted && merged == stamp && nextValue == value && nextKnown == known // NOPMD CompareObjectsWithEquals - join returns its receiver when nothing changed
                && nextReference == reference && (!reference || refersTo(nextStored))) {
            return this;
        }
        return new FieldRelease(merged, nextValue, nextKnown, nextStored, nextReference, nextAttempted, this);
    }

    /**
     * Of the releases in a row that stored the same, this one being the latest, leaves out those before the last one
     * that stays. A read of that value takes the latest, so the others only used up places of the ones that are
     * {@link #KEPT}: three threads that spin on {@code getAndSet(1)} had pushed out the release of the 0 before the one
     * that read it looked. What comes after the one that stays, or a whole row of attempts, is kept: any of them may be
     * withdrawn, and a read must then find the store that came about. One left out keeps its own link, for
     * {@link #keptIn}. There is more than one to leave out when other threads have released since their own turn to do
     * this.
     */
    void leaveOutRepeats() {
        FieldRelease stays = this;
        while (stays.attempted) {
            stays = stays.previous;
            if (stays == null || !storesAsMuchAs(stays)) {
                return;
            }
        }
        FieldRelease before = stays.previous;
        FieldRelease other = before;
        while (other != null && storesAsMuchAs(other)) {
            other = other.previous;
        }
        if (other != before) { // NOPMD CompareObjectsWithEquals - the very release
            stays.previous = other;
        }
    }

    /** {@return whether it stored a 0 or a 1} */
    boolean isAFlag() {
        return known && !reference && (value & ~1L) == 0L;
    }

    /** {@return whether the last 0, this being the latest release, was let go of as a lock is, {@link HappensBefore#isFreeLock}} */
    boolean isOfAFreeLock() {
        FieldRelease free = this;
        while (free != null && free.isAFlag() && free.value == 1L) {
            free = free.previous; // of a swap that is under way
        }
        if (free == null || !free.isAFlag()) {
            return true; // the 0 it was made with, or one that is not known
        }
        FieldRelease held = free.previous;
        if (held == null) {
            return free.cut; // else somebody stored a 0 first of all: it was made closed
        }
        FieldRelease before = held.previous;
        return !held.known || (held.isAFlag() && held.value == 1L && (before == null || !before.known || before.isAFlag()));
    }

    private boolean storesAsMuchAs(FieldRelease other) {
        return known && other.known && value == other.value && reference == other.reference
                && (!reference || refersTo(other.get()));
    }

    /**
     * {@return this release if it is still among the kept ones of {@code latest}, or else the last one before it that is;
     * {@code null} for none}
     *
     * @param latest the field's latest release
     */
    @SuppressWarnings("ReferenceEquality") // the very release
    @Nullable FieldRelease keptIn(@Nullable FieldRelease latest) {
        for (FieldRelease mine = this; mine != null; mine = mine.previous) {
            for (FieldRelease kept = latest; kept != null; kept = kept.previous) {
                if (kept == mine) { // NOPMD CompareObjectsWithEquals - identity is the point
                    return mine;
                }
            }
        }
        return null;
    }

    /** {@return the {@code kept}th release, counting this one as the first, or the last there is} */
    FieldRelease oldest(int kept) {
        FieldRelease last = this;
        for (int i = 1; i < kept; i++) {
            FieldRelease next = last.previous;
            if (next == null) {
                break;
            }
            last = next;
        }
        return last;
    }

    /**
     * Clears the link past the {@code kept}th release, counting this one as the first.
     *
     * @return the release the link led to, which the field no longer keeps; {@code null} when
     *         nothing was cut
     */
    @Nullable FieldRelease trim(int kept) {
        FieldRelease last = this;
        for (int i = 1; i < kept && last != null; i++) {
            last = last.previous;
        }
        if (last == null) {
            return null;
        }
        FieldRelease dropped = last.previous;
        if (dropped != null) {
            last.cut = true;
            last.previous = null;
        }
        return dropped;
    }

    /**
     * {@return what the latest kept release that stored {@code read} published, or that
     * stored the object {@code readObject} when {@code byReference}; {@code null} for none}
     *
     * <p>The latest that matches, because a read returns the value last stored, and a later
     * release with the same value is the write the read saw unless that writer has not
     * stored yet (the #813 limit a value stored twice keeps).
     */
    @Nullable Stamp publishedBy(long read, @Nullable Object readObject, boolean byReference,
                                int kept) {
        FieldRelease release = this;
        for (int i = 0; i < kept && release != null; i++) {
            if (release.matches(read, readObject, byReference)) {
                return release.stamp;
            }
            release = release.previous;
        }
        return null;
    }

    /** {@return whether this release stored what the read returned; one without a value matches all} */
    boolean matches(long read, @Nullable Object readObject, boolean byReference) {
        return !known
                || (value == read && (!reference || !byReference || refersTo(readObject)));
    }
}
