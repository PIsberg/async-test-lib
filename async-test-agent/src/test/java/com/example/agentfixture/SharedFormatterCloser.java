package com.example.agentfixture;

import java.io.Closeable;
import java.util.Formatter;
import java.util.FormatterClosedException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One {@code Formatter} two workers share: closed by one while the other still writes a line through
 * it, or only once both have written (#2206).
 */
public final class SharedFormatterCloser {

    private final Formatter formatter = new Formatter(new StringBuilder());
    private final CyclicBarrier step = new CyclicBarrier(2);
    private final AtomicInteger arrivals = new AtomicInteger();

    /** One worker closes the formatter; the other writes after it and drops the refusal, as a logger might. */
    public void closeWhileTheOtherWrites() throws Exception {
        if (arrivals.getAndIncrement() % 2 == 0) {
            write(1);
            formatter.close();
            step.await(10, TimeUnit.SECONDS);
        } else {
            step.await(10, TimeUnit.SECONDS);
            write(2);
        }
    }

    /** The fix: both workers write under the lock, wait for each other, then both close under it, each way. */
    public void writeThenCloseTogether() throws Exception {
        synchronized (this) {
            write(1);
        }
        step.await(10, TimeUnit.SECONDS);
        synchronized (this) {
            formatter.close();
            close(formatter);
        }
    }

    private static void close(Closeable closeable) throws java.io.IOException {
        closeable.close();
    }

    private void write(int line) {
        try {
            formatter.format("line %d%n", line);
        } catch (FormatterClosedException closed) {
            // the line is dropped: nothing tells the caller it was never written
        }
    }
}
