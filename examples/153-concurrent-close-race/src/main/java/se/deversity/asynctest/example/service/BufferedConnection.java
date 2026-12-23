package se.deversity.asynctest.example.service;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * A connection that owns a buffer and gives it back to a pool when it is closed. Freeing the
 * buffer twice hands it to two later owners; reading after the free reads somebody else's bytes.
 *
 * <p>{@link #unguarded} guards close() with a plain {@code boolean}, the way the findings behind
 * this example did; {@link #guarded} lets exactly one caller win an {@code AtomicBoolean} and makes
 * the close wait for in-flight reads through a read-write lock.
 *
 * <p>{@link Probe} is where a test watches the connection: the points it is called at are the ones
 * {@code ConcurrentCloseRaceDetector} records. Production code passes {@link Probe#NONE}.
 */
public final class BufferedConnection implements AutoCloseable {

    /** Called where an operation and the teardown begin and end. */
    public interface Probe {
        /** A probe that watches nothing. */
        Probe NONE = new Probe() { };

        /**
         * An operation passed the open check.
         *
         * @param connection the connection
         * @param operation  its name
         */
        default void operationStarted(Object connection, String operation) { }

        /**
         * The operation ended.
         *
         * @param connection the connection
         */
        default void operationEnded(Object connection) { }

        /**
         * The caller won the close and starts freeing.
         *
         * @param connection the connection
         */
        default void teardownStarted(Object connection) { }

        /**
         * The teardown finished.
         *
         * @param connection the connection
         */
        default void teardownEnded(Object connection) { }

        /** Called between a closer's check and its teardown; a test uses it to line two closers up. */
        default void afterCloseCheck() { }
    }

    private final boolean safe;
    private final Probe probe;
    private final AtomicInteger buffersFreed;
    private final AtomicBoolean closedGate = new AtomicBoolean();
    private final ReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private boolean closed;

    private BufferedConnection(boolean safe, Probe probe, AtomicInteger buffersFreed) {
        this.safe = safe;
        this.probe = probe;
        this.buffersFreed = buffersFreed;
    }

    /**
     * @param probe        where a test watches
     * @param buffersFreed counts each return of the buffer to the pool
     * @return a connection whose close() checks a plain boolean
     */
    public static BufferedConnection unguarded(Probe probe, AtomicInteger buffersFreed) {
        return new BufferedConnection(false, probe, buffersFreed);
    }

    /**
     * @param probe        where a test watches
     * @param buffersFreed counts each return of the buffer to the pool
     * @return a connection whose close() is exclusive and waits for in-flight reads
     */
    public static BufferedConnection guarded(Probe probe, AtomicInteger buffersFreed) {
        return new BufferedConnection(true, probe, buffersFreed);
    }

    /**
     * Reads from the buffer.
     *
     * @param whileReading runs inside the read, after the open check; a test parks the reader here
     * @return whether the read ran (false once the connection is closed)
     */
    public boolean read(Runnable whileReading) {
        if (safe) {
            lifecycle.readLock().lock();
        }
        try {
            if (closed) {
                return false;
            }
            probe.operationStarted(this, "read");
            whileReading.run();
            probe.operationEnded(this);
            return true;
        } finally {
            if (safe) {
                lifecycle.readLock().unlock();
            }
        }
    }

    @Override
    public void close() {
        boolean won = safe ? closedGate.compareAndSet(false, true) : !closed;
        probe.afterCloseCheck();
        if (!won) {
            return;
        }
        if (safe) {
            lifecycle.writeLock().lock();
        }
        try {
            probe.teardownStarted(this);
            buffersFreed.incrementAndGet();      // the buffer goes back to the pool
            closed = true;
            probe.teardownEnded(this);
        } finally {
            if (safe) {
                lifecycle.writeLock().unlock();
            }
        }
    }
}
