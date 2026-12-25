package se.deversity.asynctest;

import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.locks.ReentrantLock;

/**
 * What {@link AgentConcurrencyUtilHooks} reads of a {@link CyclicBarrier} that the barrier does not tell: its lock and the
 * generation it is in (#1246).
 */
final class BarrierFields {

    /**
     * {@code CyclicBarrier}'s private {@code generation} field, or {@code null} until it has been
     * opened for reading, which needs {@code java.util.concurrent} open to this library. The agent
     * opens it under collection weaving, the mode that weaves the barrier hooks, before the first
     * woven class runs (#1246). Set before {@link #lockField}, so a non-null lock field
     * means this one is set too.
     */
    private static volatile @Nullable Field generationField;

    /** {@code CyclicBarrier}'s private {@code lock} field, or {@code null} until it is readable. */
    private static volatile @Nullable Field lockField;

    /** {@return the barrier's lock field, opened for reading now if it can be, or {@code null}} */
    private static @Nullable Field resolve() {
        try {
            Field lock = CyclicBarrier.class.getDeclaredField("lock");
            Field generation = CyclicBarrier.class.getDeclaredField("generation");
            if (lock.getType() != ReentrantLock.class
                    || !lock.trySetAccessible() || !generation.trySetAccessible()) {
                return null;
            }
            generationField = generation;
            lockField = lock;
            return lock;
        } catch (ReflectiveOperationException | RuntimeException e) { // NOPMD - a closed package is judged by the plain call
            return null;
        }
    }

    /**
     * {@return whether the calling party, holding the barrier's lock, is the one whose
     * {@code await} trips it and runs its action} Every other party is waiting, the barrier is not
     * broken, and nothing will make this {@code await} throw before it trips: an interrupted
     * thread's would.
     */
    static boolean trips(CyclicBarrier barrier) {
        return !barrier.isBroken() && !Thread.currentThread().isInterrupted()
                && barrier.getNumberWaiting() == barrier.getParties() - 1;
    }

    /** {@return the barrier's lock, or {@code null} when it cannot be read} */
    static @Nullable ReentrantLock lockOf(CyclicBarrier barrier) {
        Field field = lockField;
        if (field == null) {
            field = resolve();
            if (field == null) {
                return null;
            }
        }
        try {
            return (ReentrantLock) field.get(barrier);
        } catch (ReflectiveOperationException | RuntimeException e) { // NOPMD - unreadable orders nothing
            return null;
        }
    }

    /** {@return the generation the barrier is in, read under its lock, or {@code null}} */
    static @Nullable Object generationOf(CyclicBarrier barrier) {
        Field field = generationField;
        if (field == null) {
            return null;
        }
        try {
            return field.get(barrier);
        } catch (ReflectiveOperationException | RuntimeException e) { // NOPMD - unreadable orders nothing
            return null;
        }
    }

    private BarrierFields() {
    }
}
