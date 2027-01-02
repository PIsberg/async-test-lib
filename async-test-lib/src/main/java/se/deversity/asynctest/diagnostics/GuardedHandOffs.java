package se.deversity.asynctest.diagnostics;

import java.lang.ref.WeakReference;

import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.HappensBefore.Stamp;
import se.deversity.asynctest.diagnostics.HappensBefore.ThreadClock;

/**
 * The order that an object carries when it is stored in a field under a lock and taken from it under the same lock (#1247,
 * #1814). {@link HappensBefore#releaseGuarded}, {@link HappensBefore#acquireGuarded} and {@link HappensBefore#takeGuarded}
 * say why that is an edge.
 */
final class GuardedHandOffs {

    /**
     * Tags the release of a use (#1814) so that only a take matches it, never a plain load: the
     * low half is non-zero, so a tagged value cannot equal the plain value of the same object.
     */
    private static final long USE_TAG = 0x2B99_2DDFL << 32 | 0x5EED_1814L;

    private GuardedHandOffs() { }

    /** {@link HappensBefore#releaseGuarded}. */
    static void release(@Nullable Object owner, String field, @Nullable Object stored) {
        if (owner == null || stored == null) {
            return;
        }
        int depth = HeldLocks.depth();
        if (depth == 0) {
            return;
        }
        long value = value(owner, stored);
        for (int i = 0; i < depth; i++) {
            Object lock = HeldLocks.exclusiveFromTopAsLastConfirmed(i);
            if (lock != null) {
                HappensBefore.releaseVolatile(lock, field, value, true, stored, true, true, false);
            }
        }
    }

    /** {@link HappensBefore#acquireGuarded}. */
    static void acquire(@Nullable Object owner, String field, @Nullable Object loaded) {
        if (owner == null || loaded == null) {
            return;
        }
        int depth = HeldLocks.depth();
        if (depth == 0) {
            return;
        }
        long value = value(owner, loaded);
        ThreadClock me = HappensBefore.me();
        for (int i = 0; i < depth; i++) {
            Object lock = HeldLocks.exclusiveFromTopAsLastConfirmed(i);
            if (lock == null) {
                continue;
            }
            FieldClock clock = HappensBefore.existingFieldClock(me, lock, field);
            if (clock != null) {
                Stamp published = clock.publishedBy(value, loaded, true);
                // A busy pool stores more objects under the lock than the window keeps (#1753).
                HappensBefore.acquireStamp(me, published != null ? published : clock.agedPublishedBy(value, loaded));
            }
        }
    }

    /** The view of a plain map that a thread took last, and that map; weakly, since the thread outlives both. */
    record ViewTaken(WeakReference<Object> view, WeakReference<Object> map) {
    }

    /** {@link HappensBefore#viewTaken}. */
    static void viewTaken(Object view, Object map) {
        if (HeldLocks.depth() == 0) {
            return;
        }
        ThreadClock me = HappensBefore.me();
        ViewTaken last = me.lastView;
        if (last == null || !last.view().refersTo(view) || !last.map().refersTo(map)) {
            me.lastView = new ViewTaken(new WeakReference<>(view), new WeakReference<>(map));
        }
    }

    /** {@link HappensBefore#mapBehind}. */
    static @Nullable Object mapBehind(Object container) {
        ViewTaken last = HappensBefore.me().lastView;
        return last != null && last.view().refersTo(container) ? last.map().get() : null;
    }

    /** Publishes a use as {@code lock} is let go; see {@link HappensBefore#noteGuardedUse}. */
    static void releaseUse(Object lock, Object owner, String field, Object used) {
        HappensBefore.releaseVolatile(lock, field, value(owner, used) ^ USE_TAG, true, used, true, true, false);
    }

    /** Receives every use of {@code used} published under {@code lock}; see {@link HappensBefore#takeGuarded}. */
    static void acquireUse(Object lock, Object owner, String field, Object used) {
        ThreadClock me = HappensBefore.me();
        FieldClock clock = HappensBefore.existingFieldClock(me, lock, field);
        if (clock != null) {
            long value = value(owner, used) ^ USE_TAG;
            Stamp published = clock.publishedBy(value, used, true);
            HappensBefore.acquireStamp(me, published != null ? published : clock.agedPublishedBy(value, used));
        }
    }

    /**
     * {@return the value a guarded release records: the owner's identity hash above the stored
     * object's}, so one lock and field shared by several owners keep their stores apart. The
     * object itself is still compared by identity; only the owner is compared by hash.
     */
    private static long value(Object owner, Object object) {
        return ((long) System.identityHashCode(owner) << 32)
                | (System.identityHashCode(object) & 0xFFFF_FFFFL);
    }
}
