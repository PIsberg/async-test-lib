package com.example.agentfixture;

import java.util.ArrayList;
import java.util.List;

/**
 * A ledger whose every access is a {@code synchronized} method, so each monitor comes from an access
 * flag (#2113). The order of its entries says who got the monitor when.
 */
public class SynchronizedMethodLedger {

    private static int sharedEntries;

    private final List<Integer> order = new ArrayList<>();
    private int entries;

    /** Writes down {@code worker}, in two field accesses a controlled schedule may pause between. */
    public synchronized void enter(int worker) {
        entries = entries + 1;
        order.add(worker);
    }

    /** Writes down {@code worker} and leaves by an exception. */
    public synchronized void enterAndFail(int worker) {
        entries = entries + 1;
        order.add(worker);
        throw new IllegalStateException("worker " + worker + " leaves by an exception");
    }

    /** {@return how many entries were made} */
    public synchronized int entries() {
        return entries;
    }

    /** {@return who entered, in the order they did} */
    public synchronized List<Integer> order() {
        return new ArrayList<>(order);
    }

    /** Counts under the monitor of the class. */
    public static synchronized void enterShared() {
        sharedEntries = sharedEntries + 1;
    }

    /** {@return the count since the last call} */
    public static synchronized int takeShared() {
        int count = sharedEntries;
        sharedEntries = 0;
        return count;
    }
}
