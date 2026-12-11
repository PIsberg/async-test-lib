package com.example.agentfixture;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;

/**
 * A context every worker shares, whose lock is released by the context's {@link #close()} rather
 * than by {@code unlock()} (#2097), the shape of Chronicle Map's query context (#1986) but with
 * one lock object across threads. The lock does no locking of its own: what is tested is the
 * bookkeeping of the woven calls, which records the hold after {@code lock()} and must end it at
 * the {@code close()}.
 */
public final class SharedClosingContext implements AutoCloseable {

    /** The one context every worker uses. */
    public static final SharedClosingContext SHARED = new SharedClosingContext();

    private final Lock lock = new EntryLock();
    private final Object gate = new Object();
    private long afterClose;
    private long gated;

    /** Ends the hold of {@link #lock}, as the context's close does in Chronicle. */
    @Override
    public void close() {
    }

    /** Takes the lock, closes the context, then writes with nothing held: a race. */
    public static void writeAfterTheClose() {
        SHARED.lock.lock();
        SHARED.close();
        SHARED.afterClose++;
    }

    /**
     * Takes the gate then the lock, and the lock then (after its close) the gate. Only the first
     * nests the two: the second takes the gate after the lock was released.
     */
    public static void gateAroundTheLockThenTheLockReleasedBeforeTheGate() {
        synchronized (SHARED.gate) {
            SHARED.lock.lock();
            SHARED.close();
            SHARED.gated++;
        }
        SHARED.lock.lock();
        SHARED.close();
        synchronized (SHARED.gate) {
            SHARED.gated++;
        }
    }

    /** The context's lock, declared in the context's class. */
    public final class EntryLock implements Lock {
        @Override
        public void lock() {
        }

        @Override
        public void lockInterruptibly() {
        }

        @Override
        public boolean tryLock() {
            return true;
        }

        @Override
        public boolean tryLock(long time, TimeUnit unit) {
            return true;
        }

        @Override
        public void unlock() {
        }

        @Override
        public Condition newCondition() {
            throw new UnsupportedOperationException();
        }
    }
}
