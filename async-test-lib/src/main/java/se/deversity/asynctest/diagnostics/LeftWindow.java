package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.diagnostics.HappensBefore.Stamp;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The releases that last left one swapped reference slot's window, a ring of
 * {@value #SIZE} written in turn (#1331). A read whose value's release more than sixteen
 * completed swaps pushed out of the window before its lookup finds it here, up to
 * {@value #SIZE} swaps further. Allocated once per slot, the first time a release leaves its
 * window, with room for {@value #PART} releases; each time those are full it gets room for as many more, until it has
 * {@value #SIZE}, so a slot pays for the swaps it has seen. It keeps those releases, and their clocks, alive
 * beside the window's sixteen. A field that holds a number has one only once a reader came too late for the release of what it
 * read.
 *
 * <p>Measured on lock-free stacks that threads push to and pop from as fast as they can, a correct run was
 * reported in 12 of 45 runs with 8 threads and in 31 of 45 with 16 when the ring held 32; with 256 it was 1 and 23, and with 1,024 none.
 */
final class LeftWindow extends AtomicReferenceArray<@Nullable AtomicReferenceArray<FieldRelease>> {

    private static final long serialVersionUID = 1L;

    /** Releases kept at most, a power of two. */
    static final int SIZE = 1024;

    /** Releases it gets room for at a time, a power of two. */
    static final int PART = 32;

    private final AtomicInteger written = new AtomicInteger();

    LeftWindow() {
        super(SIZE / PART);
    }

    void add(FieldRelease release) {
        int at = written.getAndIncrement() & (SIZE - 1);
        AtomicReferenceArray<FieldRelease> part = get(at / PART);
        if (part == null) {
            AtomicReferenceArray<FieldRelease> created = new AtomicReferenceArray<>(PART);
            part = compareAndSet(at / PART, null, created) ? created : get(at / PART);
        }
        if (part != null) {
            part.set(at % PART, release);
        }
    }

    /**
     * {@return what the newest kept release that stored the object {@code read}, as
     * {@code value}, or that number when not {@code byReference}, published; {@code null} for none} Only a release that
     * said what it stored counts: one that did not would match every read.
     */
    @Nullable Stamp publishedBy(long value, @Nullable Object read, boolean byReference) {
        int newest = written.get();
        for (int i = 1; i <= SIZE; i++) {
            int at = (newest - i) & (SIZE - 1);
            AtomicReferenceArray<FieldRelease> part = get(at / PART);
            if (part == null) {
                i += at % PART; // never needed so far, or another thread is about to put the first one in
                continue;
            }
            FieldRelease release = part.get(at % PART);
            if (release != null && release.known && release.reference == byReference
                    && release.matches(value, read, byReference)) {
                return release.stamp;
            }
        }
        return null;
    }
}
