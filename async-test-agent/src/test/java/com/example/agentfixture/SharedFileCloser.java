package com.example.agentfixture;

import java.io.Closeable;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One {@code RandomAccessFile} two workers share, as QuickFIX/J's {@code FileStore} shares its
 * message file: closed by one, a reset, while the other still stores into it (async-findings 90),
 * or only once both have stored (#2206).
 */
public final class SharedFileCloser {

    private final Path path;
    private final RandomAccessFile file;
    private RandomAccessFile reopened;
    private final CyclicBarrier step = new CyclicBarrier(2);
    private final AtomicInteger arrivals = new AtomicInteger();

    public SharedFileCloser() {
        try {
            path = Files.createTempFile("shared-file-closer", ".dat");
            path.toFile().deleteOnExit();
            file = new RandomAccessFile(path.toFile(), "rw");
            reopened = new RandomAccessFile(path.toFile(), "rw");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** One worker closes the file; the other stores after it and swallows the refusal, as the store does. */
    public void closeWhileTheOtherStores() throws Exception {
        if (arrivals.getAndIncrement() % 2 == 0) {
            store(1);
            file.close();
            step.await(10, TimeUnit.SECONDS);
        } else {
            step.await(10, TimeUnit.SECONDS);
            store(2);
        }
    }

    /** {@link #closeWhileTheOtherStores}, closed through a helper that takes any {@code Closeable}, as QuickFIX/J's does. */
    public void closeThroughAHelperWhileTheOtherStores() throws Exception {
        if (arrivals.getAndIncrement() % 2 == 0) {
            store(1);
            close(file);
            step.await(10, TimeUnit.SECONDS);
        } else {
            step.await(10, TimeUnit.SECONDS);
            store(2);
        }
    }

    private static void close(Closeable closeable) throws IOException {
        if (closeable != null) {
            closeable.close();
        }
    }

    /** The fix: both workers store, wait for each other, then both close, each way; a close is idempotent. */
    public void storeThenCloseTogether() throws Exception {
        synchronized (this) {
            store(1);
        }
        step.await(10, TimeUnit.SECONDS);
        file.close();
        close(file);
    }

    /** The fix for a reset: store, close through the helper and reopen, all under one lock. */
    public synchronized void resetOrStoreUnderTheLock() throws IOException {
        if (arrivals.getAndIncrement() % 4 == 0) {
            close(reopened);
            reopened = new RandomAccessFile(path.toFile(), "rw");
        }
        reopened.seek(reopened.length());
        reopened.writeInt(3);
    }

    private boolean store(int message) {
        try {
            file.seek(file.length());
            file.writeInt(message);
            return true;
        } catch (IOException closed) {
            return false; // the caller is told nothing more: the message is gone
        }
    }
}
