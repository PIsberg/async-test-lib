package se.deversity.asynctest.example;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Counts sold tickets in an {@code AtomicReference<Integer>}.
 *
 * <p>{@link #sellOnceByValue} expects the number, which is boxed again for the call: from 128 on that is another object,
 * and the swap fails with nobody else there. {@link #sellOnce} expects the object it read.
 */
public final class TicketCounter {

    /** Hears of the swaps, for a test that records them. */
    public interface Swaps {
        /** An object that was read from the counter. */
        void read(Object value);

        /** A swap that failed: what it expected, and what is there. */
        void refused(Object expected, Object actual);
    }

    private final AtomicReference<Integer> sold;
    private final Swaps swaps;

    public TicketCounter(int soldAlready, Swaps swaps) {
        this.sold = new AtomicReference<>(soldAlready);
        this.swaps = swaps;
    }

    /** The bug: {@code seen} is a number, and the swap wants the object. {@return whether a ticket was sold} */
    public boolean sellOnceByValue() {
        int seen = sold.get();
        return swap(seen, seen + 1);
    }

    /** The fix: the object {@code get} returned. {@return whether a ticket was sold} */
    public boolean sellOnce() {
        Integer seen = sold.get();
        swaps.read(seen);
        return swap(seen, seen + 1);
    }

    private boolean swap(Integer expected, Integer next) {
        boolean swapped = sold.compareAndSet(expected, next);
        if (!swapped) {
            swaps.refused(expected, sold.get());
        }
        return swapped;
    }

    public int sold() {
        return sold.get();
    }
}
