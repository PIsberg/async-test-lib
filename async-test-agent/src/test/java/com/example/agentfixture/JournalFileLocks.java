package com.example.agentfixture;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A journal that appends under a file lock, the way application code does, recording nothing
 * (#2188).
 *
 * <p>{@link #appendThroughOwnChannel} opens a channel per call and locks the whole file: two threads
 * of one JVM doing this throw {@code OverlappingFileLockException} whenever their holds meet,
 * because a {@code FileLock} belongs to the JVM. {@link #appendUnderJvmLock} makes the same calls
 * inside a {@code ReentrantLock} every caller shares, which is the fix.
 */
public class JournalFileLocks {

    private static final Path FILE = createFile();

    private final ReentrantLock writers = new ReentrantLock();

    private static Path createFile() {
        try {
            Path file = Files.createTempFile("journal-file-locks", ".log");
            file.toFile().deleteOnExit();
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void append() throws IOException {
        try (FileChannel channel = FileChannel.open(FILE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
             FileLock lock = channel.lock()) {
            channel.write(java.nio.ByteBuffer.wrap(new byte[] {'x'}));
        }
    }

    /**
     * Locks the journal through a channel of this call's own: the defect.
     *
     * @throws IOException if the journal cannot be written
     */
    public void appendThroughOwnChannel() throws IOException {
        try {
            append();
        } catch (java.nio.channels.OverlappingFileLockException e) {
            // the race this fixture models; the detector reports it whether or not it was hit
        }
    }

    /**
     * Makes the same calls under a JVM lock every writer shares: the fix.
     *
     * @throws IOException if the journal cannot be written
     */
    public void appendUnderJvmLock() throws IOException {
        writers.lock();
        try {
            append();
        } finally {
            writers.unlock();
        }
    }
}
