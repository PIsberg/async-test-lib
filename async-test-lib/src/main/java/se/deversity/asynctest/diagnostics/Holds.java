package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.diagnostics.HappensBefore.Stamp;

import org.jspecify.annotations.Nullable;

/**
 * The numbers a thread has taken for locks, each with what the 0 had published that it swapped its 1 for.
 *
 * <p>A lock orders its holders after nobody ({@link LockWord}), and whether a number is one shows only later: when another
 * thread counts on from the holder's 1, or the holder stores another number itself. The holder comes after the store of that 0
 * from then on, as any reader of it does. The field may keep none of its releases from back then, so its thread keeps this.
 *
 * <p>Read and written by that thread only.
 */
final class Holds {

    /** How many are kept. A flag that is set once and never cleared stays one, so the oldest makes room. */
    private static final int MOST = 8;

    private @Nullable LockWord @Nullable [] words;
    private @Nullable Stamp @Nullable [] published;
    private int size;

    /** What {@link #stored} dropped last, when that store let go of the lock. */
    private @Nullable Stamp letGo;

    /** The thread took the lock {@code word}, whose 0 had published {@code before}. */
    void add(LockWord word, @Nullable Stamp before) {
        drop(word);
        if (before == null) {
            return;
        }
        LockWord[] held = words;
        Stamp[] stamps = published;
        if (held == null || stamps == null) {
            held = new LockWord[MOST];
            stamps = new Stamp[MOST];
            words = held;
            published = stamps;
        }
        if (size == MOST) {
            removeAt(0, held, stamps);
        }
        held[size] = word;
        stamps[size] = before;
        size++;
    }

    /** Forgets the hold of {@code word}. {@return what was published before it, {@code null} for nothing} */
    @SuppressWarnings("ReferenceEquality") // the very field
    @Nullable Stamp drop(LockWord word) {
        LockWord[] held = words;
        Stamp[] stamps = published;
        if (held != null && stamps != null) {
            for (int i = size - 1; i >= 0; i--) {
                if (held[i] == word) { // NOPMD CompareObjectsWithEquals - identity is the point
                    return removeAt(i, held, stamps);
                }
            }
        }
        return null;
    }

    /**
     * The thread has released a store of the number {@code value} in {@code word}.
     *
     * @param frees whether it lets go of the lock with it
     * @return what the thread comes after from now on, {@code null} for nothing: it holds no lock with a number that is no 1
     */
    @Nullable Stamp stored(LockWord word, long value, boolean frees) {
        Stamp before = value == 1L ? null : drop(word);
        letGo = frees ? before : null;
        return frees ? null : before;
    }

    /** The store {@link #stored} was told of last did not come about. {@return what the thread comes after from now on} */
    @Nullable Stamp withdrawn() {
        Stamp before = letGo; // another thread has counted on from its 1
        letGo = null;
        return before;
    }

    private @Nullable Stamp removeAt(int at, @Nullable LockWord[] held, @Nullable Stamp[] stamps) {
        Stamp removed = stamps[at];
        size--;
        System.arraycopy(held, at + 1, held, at, size - at);
        System.arraycopy(stamps, at + 1, stamps, at, size - at);
        held[size] = null;
        stamps[size] = null;
        return removed;
    }
}
