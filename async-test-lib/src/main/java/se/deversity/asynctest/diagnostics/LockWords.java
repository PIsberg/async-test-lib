package se.deversity.asynctest.diagnostics;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.HappensBefore.FieldClock;
import se.deversity.asynctest.diagnostics.HappensBefore.Stamp;
import se.deversity.asynctest.diagnostics.HappensBefore.ThreadClock;

/**
 * How a number that threads take for a lock, by a swap of its 0 for a 1, orders them in {@link HappensBefore}: a taker after the
 * one that opened it and after no earlier holder, until the number turns out to be no lock ({@link LockWord}, {@link Holds}).
 * Called by the hooks in {@code telemetry}, on the thread that swaps, stores or looks.
 *
 * @since 1.17.0
 */
@API(status = Status.INTERNAL)
public final class LockWords {

    private LockWords() {
    }

    /**
     * {@return whether the calling thread took {@code field} of {@code owner} as a lock ({@link #taken}) and nobody has
     * stored another number since} The 1 it holds is then the thread's own, and reading it orders the thread after nobody.
     *
     * @param owner the object the field belongs to; {@code null} is ignored
     * @param field the field's name; {@code null} is ignored
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static boolean isHeld(@Nullable Object owner, @Nullable String field) {
        if (owner == null || field == null) {
            return false;
        }
        ThreadClock me = HappensBefore.me();
        return HappensBefore.fieldClock(me, owner, field).isHeldBy(me.thread);
    }

    /**
     * {@return whether the number other than 0 that the calling thread last read in {@code field} of {@code owner} is its own: it
     * took the field as a lock ({@link #taken}), and nobody else has stored there since} Unlike {@link #isHeld} that is so while
     * the owner of a reentrant lock counts in the number how often it entered. What it stores then loses nobody's update (#2292).
     *
     * @param owner the object the field belongs to; {@code null} is ignored
     * @param field the field's name
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static boolean isOwn(@Nullable Object owner, String field) {
        if (owner == null) {
            return false;
        }
        ThreadClock me = HappensBefore.me();
        return HappensBefore.fieldClock(me, owner, field).isTakenBy(me.thread);
    }

    /**
     * The calling thread raised the number in {@code field} from 0 by counting, as {@code if (busy.getAndIncrement() == 0)} does. It
     * comes after each thread that stored a 0 there once the number had been counted in: the owner that let go of it with
     * {@code busy.set(0)} (#2292). That is all it comes after. Those that raised the number meanwhile have let go of nothing, and
     * ordering them would hide the races of whoever bumps a statistic.
     *
     * @param owner the object the field belongs to; {@code null} is ignored
     * @param field the field's name
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void countedFromZero(@Nullable Object owner, String field) {
        if (owner != null) {
            ThreadClock me = HappensBefore.me();
            HappensBefore.acquireStamp(me, HappensBefore.fieldClock(me, owner, field).countedFromZero());
        }
    }

    /**
     * The calling thread found the 0 in {@code field} that it is about to swap a 1 for, as one takes a lock: it comes after the
     * thread that opened the field, if one did, and after none of those that held the lock since ({@link LockWord}).
     *
     * @param owner the object the field belongs to; {@code null} is ignored
     * @param field the field's name
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void acquireOpening(@Nullable Object owner, String field) {
        if (owner == null) {
            return;
        }
        ThreadClock me = HappensBefore.me();
        FieldClock clock = HappensBefore.fieldClock(me, owner, field);
        HappensBefore.acquireStamp(me, clock.awaitSwapOf(HappensBefore.PRIMITIVE, 0L, me, true));
        HappensBefore.acquireStamp(me, clock.opened());
    }

    /**
     * {@link #acquireOpening}, once the calling thread has swapped its 1 in. Releases that.
     *
     * @param owner the object the field belongs to; {@code null} is ignored
     * @param field the field's name
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void taken(@Nullable Object owner, String field) {
        if (owner == null) {
            return;
        }
        acquireOpening(owner, field);
        ThreadClock me = HappensBefore.me();
        FieldClock clock = HappensBefore.fieldClock(me, owner, field);
        Stamp before = clock.publishedByZero();
        me.took(clock);
        clock.takenBy(me.thread, me.current);
        clock.release(me.current, 1L, true, null, false, false);
        me.forgetRelease();
        me.published = true;
        if (clock.wasCountedOn()) {
            clock.freedBy(me.thread);
            HappensBefore.acquireStamp(me, before);
        } else {
            me.holds.add(clock, before);
        }
    }

    /**
     * The calling thread found that a lock it took ({@link #taken}) is no longer its own, though it let go of none. When the
     * number is no lock, it comes after the store of the 0 it swapped from now on.
     *
     * @param owner    the object the field belongs to; {@code null} is ignored
     * @param field    the field's name
     * @param isNoLock whether the field holds another number than that lock would, or is not taken for a lock any more
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void lost(@Nullable Object owner, String field, boolean isNoLock) {
        if (owner != null) {
            ThreadClock me = HappensBefore.me();
            FieldClock clock = HappensBefore.fieldClock(me, owner, field);
            Stamp before = me.holds.drop(clock);
            if (isNoLock) {
                clock.freedBy(me.thread);
            }
            if (!clock.isHeld()) {
                HappensBefore.acquireStamp(me, before);
            }
        }
    }

    /**
     * The calling thread took {@code field} as a lock by a get-and-set that found the 0, and has acquired what that published.
     *
     * @param owner the object the field belongs to; {@code null} is ignored
     * @param field the field's name
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void exchanged(@Nullable Object owner, String field) {
        if (owner != null) {
            ThreadClock me = HappensBefore.me();
            FieldClock clock = HappensBefore.fieldClock(me, owner, field);
            me.took(clock);
            clock.takenBy(me.thread, me.current);
        }
    }

    /**
     * The calling thread found {@code value} in {@code field} and not the 0 that it would have swapped a 1 for. It comes after
     * the store of that, unless it is the 1 by which a thread took the lock: which of them takes it first is up to the schedule.
     * One that then goes on without the lock is the loser in every schedule that gets there, such as the second of two that each
     * bring a half, and puts them together. So it comes after what the taker had done before it took the lock, from its next
     * access on, unless it takes the lock first (#2292).
     *
     * @param owner  the object the field belongs to; {@code null} is ignored
     * @param field  the field's name
     * @param value  the number it found
     * @param before what {@link HappensBefore#releasedSoFar} returned before that
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void missed(@Nullable Object owner, String field, long value, @Nullable Object before) {
        if (owner != null) {
            ThreadClock me = HappensBefore.me();
            FieldClock clock = HappensBefore.fieldClock(me, owner, field);
            // One that has just swapped the 1 in is listed until it has taken the lock.
            if (value != 1L || (!clock.isOneOfATaker() && !clock.isBeingSwappedIn(HappensBefore.PRIMITIVE, 1L, me) && !clock.isOneOfATaker())) {
                HappensBefore.acquireVolatile(owner, field, value, before);
            } else {
                // A taker that is not listed as the holder yet may be about to say what it had done. Should this one let go and the
                // next take the lock in between, the loser comes after that next one instead.
                Stamp stalled = clock.isHeld() ? null : clock.awaitSwapOf(HappensBefore.PRIMITIVE, 1L, me);
                me.lostTo(clock, stalled != null ? stalled : clock.takenAfter());
            }
        }
    }

    /**
     * The release of a swap from 1 to 0 by which the calling thread let go of a lock that {@link #isHeld} says it had.
     *
     * @param owner the object the field belongs to; {@code null} is ignored
     * @param field the field's name
     * @since 1.17.0
     */
    @API(status = Status.INTERNAL)
    public static void freed(@Nullable Object owner, String field) {
        if (owner != null) {
            ThreadClock me = HappensBefore.me();
            FieldClock clock = HappensBefore.fieldClock(me, owner, field);
            clock.release(me.current, 0L, true, null, false, false);
            clock.freedBy(me.thread); // unless the next one has it by now
            me.holds.drop(clock);
            me.forgetRelease();
            me.published = true;
        }
    }
}
