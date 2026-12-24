package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.diagnostics.HappensBefore.Stamp;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The releases that last left one swapped reference slot's window, a fixed ring of
 * {@value #SIZE} written in turn (#1331). A read whose value's release more than sixteen
 * completed swaps pushed out of the window before its lookup finds it here, up to
 * {@value #SIZE} swaps further. Allocated once per slot, the first time a release leaves its
 * window; adding one allocates nothing. It keeps that many releases, and their clocks, alive
 * beside the window's sixteen.
 */
final class LeftWindow extends AtomicReferenceArray<FieldRelease> {

    private static final long serialVersionUID = 1L;

    /** Releases kept, a power of two. */
    static final int SIZE = 32;

    private final AtomicInteger written = new AtomicInteger();

    LeftWindow() {
        super(SIZE);
    }

    void add(FieldRelease release) {
        set(written.getAndIncrement() & (SIZE - 1), release);
    }

    /**
     * {@return what the newest kept release that stored the object {@code read}, as
     * {@code value}, published; {@code null} for none} Only a release that said what it stored
     * counts: one that did not would match every read.
     */
    @Nullable Stamp publishedBy(long value, Object read) {
        int newest = written.get();
        for (int i = 1; i <= SIZE; i++) {
            FieldRelease release = get((newest - i) & (SIZE - 1));
            if (release != null && release.known && release.reference
                    && release.matches(value, read, true)) {
                return release.stamp;
            }
        }
        return null;
    }
}
