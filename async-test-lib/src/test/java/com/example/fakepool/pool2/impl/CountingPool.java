package com.example.fakepool.pool2.impl;

/** Keeps the table commons-pool2's generic pools keep, and counts its loans as they do (#2217). */
public final class CountingPool {

    private final java.util.Map<Integer, Pooled> allObjects = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong loans = new java.util.concurrent.atomic.AtomicLong();

    /** @param object what this pool lends now */
    public void lend(Object object) {
        loans.incrementAndGet();
        allObjects.put(System.identityHashCode(object), new Pooled(object, Pooled.State.ALLOCATED));
    }

    /** @return how many loans it has made */
    public long getBorrowedCount() {
        return loans.get();
    }
}
