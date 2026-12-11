package se.deversity.asynctest.diagnostics;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;

/**
 * An owner that releases the lock it hands out in its own {@code close()}, without
 * {@code unlock()}, as Chronicle Map's query context does (#1986, #2097). Only the shape matters
 * here: the lock's class is declared in the owner's class, which is how a close is matched to
 * the locks it may release.
 */
class ClosingOwner implements AutoCloseable {

    /** The lock this owner hands out. */
    final Lock lock = new EntryLock();

    /** Releases {@link #lock}; the bookkeeping is told by the woven call site, not by this body. */
    @Override
    public void close() {
    }

    /** A lock declared in the owner's class. */
    final class EntryLock implements Lock {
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

    /** A subclass's close is the inherited one, so it releases the same locks. */
    static final class Subclass extends ClosingOwner {
    }

    /** A lock declared in another class, which closing a {@link ClosingOwner} does not touch. */
    static final class Unrelated implements AutoCloseable {

        /** This owner's lock. */
        final Lock lock = new UnrelatedLock();

        @Override
        public void close() {
        }

        /** A lock declared in {@link Unrelated}. */
        final class UnrelatedLock implements Lock {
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
}
