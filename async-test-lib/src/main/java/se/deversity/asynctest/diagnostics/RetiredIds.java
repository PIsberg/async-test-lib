package se.deversity.asynctest.diagnostics;

import java.util.Arrays;

/**
 * An insert-only open-addressing set of thread ids (#2136), at most half full, where 0 marks an
 * empty slot and is no thread's id. Inserts happen in place under the lock {@link HappensBefore} retires threads under; a lookup
 * reads without it. A slot only ever goes from empty to an id, so a lookup racing an insert
 * either finds the id or stops at an empty slot, as it would have just before the insert:
 * missing a retirement only keeps an entry. It never finds an id nobody retired, which would
 * drop an entry a stamp needs. Growing and forgetting build a new set and publish it whole.
 */
final class RetiredIds {

    static final long[] NOTHING = {};

    private final java.util.concurrent.atomic.AtomicLongArray slots;
    private final int mask;
    /** Ids held; read and written only under the lock {@link HappensBefore} retires threads under. */
    private int count;

    private RetiredIds(int capacity) {
        slots = new java.util.concurrent.atomic.AtomicLongArray(capacity);
        mask = capacity - 1;
    }

    /** {@return an empty set with room for {@code ids} ids} */
    static RetiredIds holding(int ids) {
        int capacity = 16;
        while (capacity < 2L * ids) {
            capacity <<= 1;
        }
        return new RetiredIds(capacity);
    }

    int size() {
        return count;
    }

    /** {@return whether {@code more} ids can be added without passing half full} */
    boolean fits(int more) {
        return 2L * (count + more) <= slots.length();
    }

    boolean contains(long id) {
        if (id == 0) {
            return false; // the empty slot's mark, which add never stores
        }
        int at = slotOf(id);
        while (true) {
            long held = slots.getOpaque(at);
            if (held == id) {
                return true;
            }
            if (held == 0) {
                return false;
            }
            at = (at + 1) & mask;
        }
    }

    /** Adds {@code id}, ignoring 0; the caller holds the lock {@link HappensBefore} retires threads under and has made room. */
    @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(value = "AT_NONATOMIC_OPERATIONS_ON_SHARED_VARIABLE",
            justification = "count is read and written only under RETIRING")
    void add(long id) {
        if (id == 0) {
            return;
        }
        int at = slotOf(id);
        while (true) {
            long held = slots.get(at);
            if (held == id) {
                return;
            }
            if (held == 0) {
                slots.set(at, id);
                count++;
                return;
            }
            at = (at + 1) & mask;
        }
    }

    /** {@return a new set of these ids but those in {@code gone}, ascending, with room for {@code more}} */
    RetiredIds rebuilt(long[] gone, int more) {
        int kept = 0;
        for (int i = 0; i < slots.length(); i++) {
            long id = slots.get(i);
            if (id != 0 && Arrays.binarySearch(gone, id) < 0) {
                kept++;
            }
        }
        // Sized for what stays, so the last run's unretire does not leave its largest set behind.
        RetiredIds next = holding(kept + more);
        for (int i = 0; i < slots.length(); i++) {
            long id = slots.get(i);
            if (id != 0 && Arrays.binarySearch(gone, id) < 0) {
                next.add(id);
            }
        }
        return next;
    }

    private int slotOf(long id) {
        return Long.hashCode(id * 0x9E3779B97F4A7C15L) & mask;
    }
}
