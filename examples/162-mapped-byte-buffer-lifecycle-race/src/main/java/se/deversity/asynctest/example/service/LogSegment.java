package se.deversity.asynctest.example.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * A memory-mapped log segment that readers read through slices and a closer unmaps.
 *
 * <p>{@link #flagGuarded} checks a volatile {@code closed} flag before each read: a closer that
 * flips the flag and unmaps between a reader's check and its read leaves the reader on an unmapped
 * address, which crashes the JVM. {@link #lockGuarded} reads under a read lock and unmaps under the
 * write lock, so the unmap waits for every read in progress. This example never runs the cleaner:
 * {@link Probe#unmapping} is where a real segment would call {@code Unsafe.invokeCleaner}, and the
 * mapping is left to the garbage collector, so the buggy read cannot crash the test.
 */
public final class LogSegment {

    /** Told at each mapping, view, read and unmap. */
    public interface Probe {
        /** A probe that watches nothing. */
        Probe NONE = new Probe() { };

        /** @param file the file @param mapping its mapping */
        default void mapped(Path file, ByteBuffer mapping) { }

        /** @param parent the mapping @param view a slice of it @param offset where it starts */
        default void viewed(ByteBuffer parent, ByteBuffer view, long offset) { }

        /** @param buffer about to be read */
        default void reading(ByteBuffer buffer) { }

        /** @param mapping about to be unmapped */
        default void unmapping(ByteBuffer mapping) { }
    }

    /** Called between a reader's closed check and its read, so a test can hold the reader there. */
    public interface Gap {
        /** No pause. */
        Gap NONE = () -> { };

        /** Runs between the check and the read. */
        void between();
    }

    private final MappedByteBuffer mapping;
    private final boolean useLock;
    private final Probe probe;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    private LogSegment(Path file, boolean useLock, Probe probe) {
        this.useLock = useLock;
        this.probe = probe;
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            this.mapping = ch.map(FileChannel.MapMode.READ_WRITE, 0, 4096);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        probe.mapped(file, mapping);
    }

    /**
     * @param file  the segment file
     * @param probe where a test watches
     * @return a segment guarded by a closed flag only
     */
    public static LogSegment flagGuarded(Path file, Probe probe) {
        return new LogSegment(file, false, probe);
    }

    /**
     * @param file  the segment file
     * @param probe where a test watches
     * @return a segment whose unmap waits for every read in progress
     */
    public static LogSegment lockGuarded(Path file, Probe probe) {
        return new LogSegment(file, true, probe);
    }

    /**
     * Reads the byte at {@code index} through a slice of the segment.
     *
     * @param index the offset in the segment
     * @param gap   run between the closed check and the read
     * @return the byte, or {@code -1} when the segment is closed
     */
    public int read(int index, Gap gap) {
        if (useLock) {
            lock.readLock().lock();
        }
        try {
            if (closed.get()) {
                return -1;
            }
            gap.between();
            ByteBuffer slice = mapping.slice(index, 1);
            probe.viewed(mapping, slice, index);
            probe.reading(slice);
            return slice.get(0);
        } finally {
            if (useLock) {
                lock.readLock().unlock();
            }
        }
    }

    /** Closes the segment and unmaps it. */
    public void close() {
        if (useLock) {
            lock.writeLock().lock();
        }
        try {
            closed.set(true);
            probe.unmapping(mapping);
        } finally {
            if (useLock) {
                lock.writeLock().unlock();
            }
        }
    }
}
