package com.example.agentfixture;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A segment that one thread maps and later unmaps through the cleaner while another reads it,
 * recording nothing (#2191).
 *
 * <p>Each instance serves one round of two threads: the first to arrive is the closer, which maps
 * the segment, hands it to the reader through a latch and unmaps it; the other reads it. The read
 * always ends well before the unmap in time, so the JVM never touches an unmapped page here. What
 * differs is whether anything orders the unmap after the read: {@link #closeAfterAPause} only
 * sleeps, which orders nothing, so under another schedule the unmap lands while the reader is still
 * reading; {@link #closeAfterTheReaderFinished} waits for the reader's latch, which is the fix.
 */
public class MappedSegmentCloser {

    private static final sun.misc.Unsafe UNSAFE = unsafe();

    private final AtomicBoolean closerTaken = new AtomicBoolean();
    private final CountDownLatch mapped = new CountDownLatch(1);
    private final CountDownLatch read = new CountDownLatch(1);
    private volatile MappedByteBuffer segment;

    private static sun.misc.Unsafe unsafe() {
        try {
            Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return (sun.misc.Unsafe) field.get(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The closer unmaps after a pause: the defect.
     *
     * @throws Exception if the segment cannot be mapped or the wait is interrupted
     */
    public void closeAfterAPause() throws Exception {
        if (closerTaken.compareAndSet(false, true)) {
            mapSegment();
            Thread.sleep(300);
            UNSAFE.invokeCleaner(segment);
        } else {
            readSegment();
        }
    }

    /**
     * The closer unmaps once the reader said it finished: the fix.
     *
     * @throws Exception if the segment cannot be mapped or a wait is interrupted
     */
    public void closeAfterTheReaderFinished() throws Exception {
        if (closerTaken.compareAndSet(false, true)) {
            mapSegment();
            if (!read.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the reader never finished");
            }
            UNSAFE.invokeCleaner(segment);
        } else {
            readSegment();
            read.countDown();
        }
    }

    private void mapSegment() throws IOException {
        Path file = Files.createTempFile("mapped-segment", ".bin");
        file.toFile().deleteOnExit();
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            segment = channel.map(FileChannel.MapMode.READ_WRITE, 0, 64);
        }
        mapped.countDown();
    }

    private void readSegment() throws InterruptedException {
        if (!mapped.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the closer never mapped the segment");
        }
        // through a slice, as a segment reader would: the view must carry the mapping it shares
        if (segment.slice(0, 8).getInt(0) != 0) {
            throw new UncheckedIOException(new IOException("a fresh segment reads zeros"));
        }
    }
}
