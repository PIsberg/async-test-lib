package com.example.agentfixture;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;

/**
 * Chronicle Map's query context shape (#1986): an {@code AutoCloseable} context hands out a lock
 * whose class is nested in the context's, and the context's {@link #close()} releases it without
 * calling {@link Lock#unlock()}. Every entry update here is correct; nothing leaks.
 */
public final class ClosingQueryContext implements AutoCloseable {

    private final EntryLock writeLock = new EntryLock();
    private boolean held;
    private long updates;

    /** {@return the context's write lock, released by {@link #close()}} */
    public Lock writeLock() {
        return writeLock;
    }

    /** Releases the write lock if this thread took it, as Chronicle's context does. */
    @Override
    public void close() {
        held = false;
    }

    /** One correct entry update: the context's close() ends the hold. */
    public static void updateAnEntry() {
        try (ClosingQueryContext ctx = new ClosingQueryContext()) {
            ctx.writeLock().lock();
            ctx.updates++;
        }
    }

    /** The context's lock: its state lives in the context, as Chronicle's segment state does. */
    public final class EntryLock implements Lock {
        @Override
        public void lock() {
            held = true;
        }

        @Override
        public void lockInterruptibly() {
            held = true;
        }

        @Override
        public boolean tryLock() {
            held = true;
            return true;
        }

        @Override
        public boolean tryLock(long time, TimeUnit unit) {
            return tryLock();
        }

        @Override
        public void unlock() {
            held = false;
        }

        @Override
        public Condition newCondition() {
            throw new UnsupportedOperationException();
        }
    }

    /** The leak: the same shape, its lock taken and never released, the context never closed. */
    public static final class Unclosed implements AutoCloseable {
        private final Lock writeLock = new EntryLock();
        private boolean held;

        /** Takes the lock and returns holding it. */
        public static void takeAndForget() {
            new Unclosed().writeLock.lock();
        }

        @Override
        public void close() {
            held = false;
        }

        /** This context's lock. */
        public final class EntryLock implements Lock {
            @Override
            public void lock() {
                held = true;
            }

            @Override
            public void lockInterruptibly() {
                held = true;
            }

            @Override
            public boolean tryLock() {
                held = true;
                return true;
            }

            @Override
            public boolean tryLock(long time, TimeUnit unit) {
                return tryLock();
            }

            @Override
            public void unlock() {
                held = false;
            }

            @Override
            public Condition newCondition() {
                throw new UnsupportedOperationException();
            }
        }
    }
}
