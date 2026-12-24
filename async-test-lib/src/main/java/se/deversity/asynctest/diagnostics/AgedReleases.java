package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The releases of one guarded field that have left its window, by stored object, which is
 * held weakly (#1753): for each object the last release per owner, since a pool may put one
 * object into several containers under the same lock (HttpClient 4 puts an entry back into
 * its route's list and then the pool's), and a take matches the container it reads.
 * Bounded at {@value #MAX} objects and {@value #OWNERS} owners per object: past that a take
 * may find nothing, as before.
 */
final class AgedReleases {

    /** The most objects one field keeps releases for. */
    static final int MAX = 4096;

    /** The most owners kept per object; the oldest goes first. */
    static final int OWNERS = 4;

    /** Keyed by {@link IdentityKey.Weak}, looked up with a strong key (#807). */
    private final Map<Object, FieldRelease[]> byObject = new ConcurrentHashMap<>();

    /** Where the keys arrive once their object is collected. */
    private final ReferenceQueue<Object> gone = new ReferenceQueue<>();

    void put(Object stored, FieldRelease release) {
        for (Reference<?> key = gone.poll(); key != null; key = gone.poll()) {
            byObject.remove(key);
        }
        Object key = IdentityKey.lookup(stored);
        FieldRelease[] present = byObject.get(key);
        // A put racing another for the same object may lose: a missed hand-off, never a
        // wrong one.
        if (present != null) {
            byObject.replace(key, present, with(present, release));
        } else if (byObject.size() < MAX) {
            byObject.putIfAbsent(new IdentityKey.Weak(stored, gone), new FieldRelease[] {release});
        }
    }

    /** {@return {@code present} with {@code release} first, replacing the same owner's} */
    private static FieldRelease[] with(FieldRelease[] present, FieldRelease release) {
        FieldRelease[] next = new FieldRelease[Math.min(present.length + 1, OWNERS)];
        next[0] = release;
        int n = 1;
        for (FieldRelease kept : present) {
            if (n < next.length && kept.value != release.value) {
                next[n] = kept;
                n++;
            }
        }
        return n == next.length ? next : Arrays.copyOf(next, n);
    }

    /** {@return the kept release of {@code stored} as {@code value}, {@code null} for none} */
    @Nullable FieldRelease get(Object stored, long value) {
        FieldRelease[] releases = byObject.get(IdentityKey.lookup(stored));
        if (releases != null) {
            for (FieldRelease release : releases) {
                if (release.value == value) {
                    return release;
                }
            }
        }
        return null;
    }
}
