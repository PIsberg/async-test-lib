package se.deversity.asynctest.example;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * A gate that visitors wait at until somebody opens it.
 *
 * <p>{@link #awaitInsideTheLock} parks with the lock that {@link #open} needs. {@link #awaitDeafly} ignores an
 * interrupt and spins once there is one. {@link #await} is the fix for both.
 */
public final class Gate {

    /** What a visitor waits with: {@code LockSupport::parkNanos}, or a test's own call around it. */
    public interface Parking {
        void parkNanos(Object blocker, long nanos);
    }

    private final Parking parking;
    private final List<Thread> visitors = new ArrayList<>();
    private volatile boolean open;

    public Gate(Parking parking) {
        this.parking = parking;
    }

    public void open() {
        List<Thread> waiting;
        synchronized (this) {
            open = true;
            waiting = List.copyOf(visitors);
        }
        waiting.forEach(LockSupport::unpark);
    }

    /** The first bug: whoever wants to open the gate cannot get in. {@return whether it was opened in time} */
    public synchronized boolean awaitInsideTheLock(long millis) {
        visitors.add(Thread.currentThread());
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        for (long left = end - System.nanoTime(); !open && left > 0; left = end - System.nanoTime()) {
            parking.parkNanos(this, left);
        }
        return open;
    }

    /** The second bug: once the thread is interrupted, no park waits any more. {@return whether it was opened in time} */
    public boolean awaitDeafly(long millis) {
        arrive();
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        for (long left = end - System.nanoTime(); !open && left > 0; left = end - System.nanoTime()) {
            parking.parkNanos(this, left);
        }
        return open;
    }

    /** The fix. {@return whether it was opened in time} */
    public boolean await(long millis) {
        arrive();
        boolean interrupted = false;
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        for (long left = end - System.nanoTime(); !open && left > 0; left = end - System.nanoTime()) {
            parking.parkNanos(this, left);
            interrupted |= Thread.interrupted();
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return open;
    }

    private synchronized void arrive() {
        visitors.add(Thread.currentThread());
    }
}
