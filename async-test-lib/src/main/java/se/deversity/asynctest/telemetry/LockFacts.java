package se.deversity.asynctest.telemetry;

import org.jspecify.annotations.Nullable;

import java.lang.management.LockInfo;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** What the JDK itself says about a lock or a monitor, for {@link ControlledSchedule} to check its own record against. */
final class LockFacts {

    private LockFacts() { }

    /** {@return whether {@code info}, as the thread bean gave it, is about {@code held}} */
    static boolean isMonitor(Object held, @Nullable LockInfo info) {
        return info != null && System.identityHashCode(held) == info.getIdentityHashCode()
                && held.getClass().getName().equals(info.getClassName());
    }

    /** {@return whether nobody holds {@code lock}, as far as it can be asked} A write lock says so only in its text. */
    static boolean isFree(Object lock) {
        if (lock instanceof ReentrantLock reentrant) {
            return !reentrant.isLocked();
        }
        return lock.getClass() == ReentrantReadWriteLock.WriteLock.class
                && lock.toString().endsWith("[Unlocked]");
    }

    /** {@return whether the calling thread holds {@code held}} A lock that cannot be asked counts as held. */
    static boolean heldByCallingThread(Object held) {
        if (held instanceof ReentrantLock reentrant) {
            return reentrant.isHeldByCurrentThread();
        }
        if (held instanceof ReentrantReadWriteLock.WriteLock write) {
            return write.isHeldByCurrentThread();
        }
        return held instanceof Lock || Thread.holdsLock(held);
    }
}
