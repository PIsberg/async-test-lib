package se.deversity.asynctest.example;

import java.util.concurrent.locks.ReentrantLock;

/**
 * Units in stock, guarded by a {@link ReentrantLock}.
 *
 * <p>{@link #reserve} locks it. {@link #restockOnTheMonitor} was written later and says
 * {@code synchronized (lock)}, which compiles and takes the lock object's monitor instead. The two
 * have nothing to do with each other, so both methods run at once and lose updates.
 * {@link #restock} is the fix.
 */
public final class StockLevel {

    /** Told inside each guarded region, so a test can watch. */
    public interface Probe {
        Probe NONE = new Probe() { };

        default void onMonitor(Object monitor) { }

        default void locked(Object lock) { }
    }

    private final ReentrantLock lock = new ReentrantLock();
    private final Probe probe;
    private int units;

    public StockLevel(int units, Probe probe) {
        this.units = units;
        this.probe = probe;
    }

    public void reserve(int count) {
        lock.lock();
        try {
            probe.locked(lock);
            units -= count;
        } finally {
            lock.unlock();
        }
    }

    /** The bug: the lock's monitor, not the lock. */
    public void restockOnTheMonitor(int count) {
        synchronized (lock) {
            probe.onMonitor(lock);
            units += count;
        }
    }

    /** The fix: the same lock {@link #reserve} takes. */
    public void restock(int count) {
        lock.lock();
        try {
            probe.locked(lock);
            units += count;
        } finally {
            lock.unlock();
        }
    }

    public int units() {
        lock.lock();
        try {
            return units;
        } finally {
            lock.unlock();
        }
    }
}
