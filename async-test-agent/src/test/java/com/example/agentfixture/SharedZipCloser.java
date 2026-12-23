package com.example.agentfixture;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * One {@code ZipFile} two workers share, closed by one of them while the other still reads it, or
 * closed by both once both reads are done (#2180). It records nothing: the woven
 * {@code getEntry} and {@code close()} calls are the only feed.
 */
public final class SharedZipCloser {

    private final ZipFile zip;
    private final AtomicBoolean closerClaimed = new AtomicBoolean();
    private final CountDownLatch closed = new CountDownLatch(1);
    private final CyclicBarrier bothRead = new CyclicBarrier(2);

    /** Writes a one-entry zip to a temporary file and opens it. */
    public SharedZipCloser() {
        try {
            Path file = Files.createTempFile("shared-zip", ".zip");
            file.toFile().deleteOnExit();
            try (OutputStream out = Files.newOutputStream(file);
                 ZipOutputStream writer = new ZipOutputStream(out)) {
                writer.putNextEntry(new ZipEntry("a.txt"));
                writer.write("a".getBytes(StandardCharsets.UTF_8));
                writer.closeEntry();
            }
            zip = new ZipFile(file.toFile());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The bug: the first worker closes the zip it shares, and the other reads it afterwards, with
     * nothing in between telling it the zip is gone. The read throws, as a closed zip does.
     */
    public void closeWhileTheOtherReads() throws IOException, InterruptedException {
        if (closerClaimed.compareAndSet(false, true)) {
            zip.close();
            closed.countDown();
            return;
        }
        if (!closed.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the closer never closed");
        }
        try {
            zip.getEntry("a.txt");
        } catch (IllegalStateException expected) {
            // "zip file closed": what the race costs a real reader
        }
    }

    /**
     * The fix: both workers read, wait for each other, then both close. A ZipFile's close is
     * idempotent, so the second close is no teardown and nothing is used after it.
     */
    public void readThenCloseTogether() throws Exception {
        if (zip.getEntry("a.txt") == null) {
            throw new IllegalStateException("fixture entry missing");
        }
        bothRead.await(10, TimeUnit.SECONDS);
        zip.close();
    }
}
