package se.deversity.asynctest.example.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.locks.ReentrantLock;

/**
 * An append-only journal file shared with other processes, so every append takes a
 * {@code FileLock} on the whole file.
 *
 * <p>A {@code FileLock} protects the file from other processes only: it is held by the whole JVM.
 * {@link #processLockOnly} relies on it alone, so two threads appending at once collide with
 * {@code OverlappingFileLockException}. {@link #withJvmLock} also holds one {@code ReentrantLock}
 * from {@code lock()} to {@code release()}, the in-JVM lock table embedded stores keep.
 * {@link Probe} is where a test watches each lock.
 */
public final class Journal {

    /** Told around each file lock. */
    public interface Probe {
        /** A probe that watches nothing. */
        Probe NONE = new Probe() { };

        /**
         * A lock on the whole file is about to be taken.
         *
         * @param file the journal file
         */
        default void locking(Path file) { }

        /**
         * The lock was taken.
         *
         * @param file the journal file
         * @param lock the lock
         */
        default void locked(Path file, FileLock lock) { }

        /**
         * The JVM lock was entered; the returned handle is closed when it is released.
         *
         * @param jvmLock the lock
         * @return closed on release
         */
        default AutoCloseable holding(Object jvmLock) {
            return () -> { };
        }
    }

    private final Path file;
    private final ReentrantLock jvmLock;
    private final Probe probe;

    private Journal(Path file, ReentrantLock jvmLock, Probe probe) {
        this.file = file;
        this.jvmLock = jvmLock;
        this.probe = probe;
    }

    /**
     * @param file  the journal file
     * @param probe where a test watches
     * @return a journal that relies on the FileLock alone
     */
    public static Journal processLockOnly(Path file, Probe probe) {
        return new Journal(file, null, probe);
    }

    /**
     * @param file  the journal file
     * @param probe where a test watches
     * @return a journal that also holds one JVM lock around each file lock
     */
    public static Journal withJvmLock(Path file, Probe probe) {
        return new Journal(file, new ReentrantLock(), probe);
    }

    /**
     * Appends one entry under a lock on the whole file.
     *
     * @param entry the bytes to append
     */
    public void append(byte[] entry) {
        if (jvmLock != null) {
            jvmLock.lock();
        }
        try (AutoCloseable held = jvmLock == null ? () -> { } : probe.holding(jvmLock);
             FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            probe.locking(file);
            FileLock lock = ch.lock();
            probe.locked(file, lock);
            try {
                ch.write(ByteBuffer.wrap(entry));
            } finally {
                lock.release();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            if (jvmLock != null) {
                jvmLock.unlock();
            }
        }
    }
}
