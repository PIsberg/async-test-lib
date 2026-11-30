package com.example.agentfixture;

import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * ConcurrentLinkedHashMap 1.4.2's drain status, cut to its shape (#1600): an enum whose constants
 * have bodies, held in an {@code AtomicReference}, written by whoever asks for a drain and swapped
 * back to IDLE only by the holder of the eviction lock. Correct code: no A-B-A here leaves anything
 * stale. Woven because it lives in this package.
 */
public final class DrainStatusMachine {

    /** Every constant has a body, so each is an instance of an anonymous subclass. */
    public enum DrainStatus {
        IDLE { @Override boolean shouldDrain() { return false; } },
        REQUIRED { @Override boolean shouldDrain() { return true; } },
        PROCESSING { @Override boolean shouldDrain() { return false; } };

        abstract boolean shouldDrain();
    }

    private final AtomicReference<DrainStatus> drainStatus = new AtomicReference<>(DrainStatus.IDLE);
    private final ReentrantLock evictionLock = new ReentrantLock();

    /** One read followed by a drain request, as a cache read does. */
    public void readAndDrain() {
        DrainStatus status = drainStatus.get();
        if (status.shouldDrain()) {
            tryDrain();
        }
        drainStatus.lazySet(DrainStatus.REQUIRED);
        tryDrain();
    }

    private void tryDrain() {
        if (evictionLock.tryLock()) {
            try {
                drainStatus.lazySet(DrainStatus.PROCESSING);
                Thread.onSpinWait();
            } finally {
                drainStatus.compareAndSet(DrainStatus.PROCESSING, DrainStatus.IDLE);
                evictionLock.unlock();
            }
        }
    }
}
