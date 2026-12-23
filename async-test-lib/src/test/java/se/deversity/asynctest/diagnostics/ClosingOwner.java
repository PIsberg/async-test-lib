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

    /** An object of a class nested in the owner that is no lock: a monitor, released by its block. */
    final class Token {
    }

    /** A JDK read-write lock subclassed inside the owner: its unlock() is seen, so a close keeps it. */
    static final class OwnedReadWrite extends java.util.concurrent.locks.ReentrantReadWriteLock {
        private static final long serialVersionUID = 1L;
    }

    /** A read-write lock that is its own closeable context, the lockset identity behind its views. */
    static final class ClosingReadWrite implements java.util.concurrent.locks.ReadWriteLock, AutoCloseable {
        @Override
        public Lock readLock() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Lock writeLock() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
        }
    }

    /** A lock that releases itself on close. */
    static final class SelfClosingLock implements Lock, AutoCloseable {
        @Override
        public void close() {
        }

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
