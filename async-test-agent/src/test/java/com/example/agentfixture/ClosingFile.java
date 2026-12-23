package com.example.agentfixture;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;

/**
 * {@link ClosingQueryContext}'s shape on a {@code RandomAccessFile} subclass (#2250): the file's
 * {@link #close()} releases its record lock without {@link Lock#unlock()}. The {@code close()} call
 * is taken by the close-race table's {@code RandomAccessFile} row, which {@code LockOwnerCloseWeaver}
 * never sees, so the row's own hook must credit the release.
 */
public final class ClosingFile extends RandomAccessFile {

    private final RecordLock recordLock = new RecordLock();
    private boolean held;

    private ClosingFile(File file) throws IOException {
        super(file, "rw");
    }

    /** One correct record update: the file's close() ends the hold. */
    public static void updateARecord() throws IOException {
        File file = File.createTempFile("closing-file", ".dat");
        try (ClosingFile records = new ClosingFile(file)) {
            records.recordLock.lock();
            records.write(1);
        } finally {
            if (!file.delete()) {
                file.deleteOnExit();
            }
        }
    }

    @Override
    public void close() throws IOException {
        held = false;
        super.close();
    }

    /** The file's record lock: its state lives in the file, as #1986's context keeps its own. */
    public final class RecordLock implements Lock {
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
