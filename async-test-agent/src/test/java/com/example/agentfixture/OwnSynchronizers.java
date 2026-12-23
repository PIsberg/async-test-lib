package com.example.agentfixture;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.AbstractQueuedLongSynchronizer;
import java.util.concurrent.locks.AbstractQueuedSynchronizer;
import java.util.concurrent.locks.LockSupport;

/** Counters behind synchronizers of the user's own that are no {@code Lock} (#2271). */
public final class OwnSynchronizers {

    /** The mutex of the class's javadoc. */
    public static final class Mutex extends AbstractQueuedSynchronizer {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean tryAcquire(int ignored) {
            return compareAndSetState(0, 1);
        }

        /** Takes its time to return, so the next thread is often in before it has. */
        @Override
        protected boolean tryRelease(int ignored) {
            setState(0);
            LockSupport.parkNanos(50_000);
            return true;
        }

        void enter() {
            acquire(1);
        }

        void leave() {
            release(1);
        }
    }

    /** The same on the {@code long} twin, called from outside. */
    public static final class LongMutex extends AbstractQueuedLongSynchronizer {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean tryAcquire(long ignored) {
            return compareAndSetState(0, 1);
        }

        @Override
        protected boolean tryRelease(long ignored) {
            setState(0);
            return true;
        }
    }

    /** Lets two threads in at a time, through the exclusive methods. */
    public static final class Pair extends AbstractQueuedSynchronizer {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean tryAcquire(int ignored) {
            int in = getState();
            return in < 2 && compareAndSetState(in, in + 1);
        }

        @Override
        protected boolean tryRelease(int ignored) {
            while (true) {
                int in = getState();
                if (compareAndSetState(in, in - 1)) {
                    return true;
                }
            }
        }
    }

    /** A mutex a thread may take again, with a condition, whose holds go in one release. */
    public static final class Reentrant extends AbstractQueuedSynchronizer {
        private static final long serialVersionUID = 1L;

        private final ConditionObject changed = new ConditionObject();

        @Override
        protected boolean tryAcquire(int holds) {
            if (getExclusiveOwnerThread() == Thread.currentThread()) {
                setState(getState() + holds);
                return true;
            }
            if (compareAndSetState(0, holds)) {
                setExclusiveOwnerThread(Thread.currentThread());
                return true;
            }
            return false;
        }

        @Override
        protected boolean tryRelease(int holds) {
            int left = getState() - holds;
            if (left == 0) {
                setExclusiveOwnerThread(null);
            }
            setState(left);
            return left == 0;
        }

        @Override
        protected boolean isHeldExclusively() {
            return getExclusiveOwnerThread() == Thread.currentThread();
        }

        boolean tryLock() {
            return tryAcquire(1);
        }
    }

    private final Reentrant tried = new Reentrant();
    private final Reentrant again = new Reentrant();
    private final Reentrant waited = new Reentrant();
    private boolean mayGoOn;
    private int triedCount;
    private int againCount;
    private int waitedCount;
    private final Mutex mutex = new Mutex();
    private final LongMutex longMutex = new LongMutex();
    private final Pair pair = new Pair();
    private int mutexCount;
    private int longMutexCount;
    private int pairCount;

    public void underAMutex() throws InterruptedException {
        mutex.enter();
        try {
            mutexCount++;
        } finally {
            mutex.leave();
        }
        mutex.acquireInterruptibly(1);
        try {
            mutexCount++;
        } finally {
            mutex.release(1);
        }
        if (mutex.tryAcquireNanos(1, TimeUnit.SECONDS.toNanos(10))) {
            try {
                mutexCount++;
            } finally {
                mutex.release(1);
            }
        }
    }

    public void underATryLock() {
        if (!tried.tryLock()) {
            tried.acquire(1);
        }
        try {
            triedCount++;
        } finally {
            tried.release(1);
        }
    }

    public void takenTwice() {
        again.acquire(1);
        again.acquire(2);
        againCount++;
        again.release(1);
        againCount++;
        again.release(2);
    }

    /** One thread waits for the flag, the other sets it. */
    public void waitingInIt(boolean waits) throws InterruptedException {
        waited.acquire(1);
        try {
            waitedCount++;
            if (waits) {
                while (!mayGoOn) {
                    waited.changed.await();
                }
                mayGoOn = false;
            } else {
                mayGoOn = true;
                waited.changed.signal();
            }
            waitedCount++;
        } finally {
            waited.release(1);
        }
    }

    public void underALongMutex() {
        longMutex.acquire(1L);
        try {
            longMutexCount++;
        } finally {
            longMutex.release(1L);
        }
    }

    public void twoAtATime() {
        pair.acquire(1);
        try {
            int seen = pairCount;
            Thread.yield();
            pairCount = seen + 1;
        } finally {
            pair.release(1);
        }
    }
}
