package com.example.agentfixture;

import java.io.Closeable;
import java.util.Scanner;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One {@code Scanner} two workers share: closed by one while the other still reads lines from it,
 * or only once both have read (#2206).
 */
public final class SharedScannerCloser {

    private final Scanner scanner = new Scanner("one\ntwo\nthree\nfour\n");
    private final CyclicBarrier step = new CyclicBarrier(2);
    private final AtomicInteger arrivals = new AtomicInteger();

    /** One worker closes the scanner; the other reads after it and takes the refusal for the end of input. */
    public void closeWhileTheOtherReads() throws Exception {
        if (arrivals.getAndIncrement() % 2 == 0) {
            read();
            scanner.close();
            step.await(10, TimeUnit.SECONDS);
        } else {
            step.await(10, TimeUnit.SECONDS);
            read();
        }
    }

    /**
     * The fix: both workers read under the lock, wait for each other, then both close under it,
     * each way. A Scanner's close checks a plain flag, so two closes at once can race inside it.
     */
    public void readThenCloseTogether() throws Exception {
        synchronized (this) {
            read();
        }
        step.await(10, TimeUnit.SECONDS);
        synchronized (this) {
            scanner.close();
            close(scanner);
        }
    }

    private static void close(Closeable closeable) throws java.io.IOException {
        closeable.close();
    }

    private String read() {
        try {
            return scanner.hasNext() ? scanner.nextLine() : "";
        } catch (IllegalStateException closed) {
            return ""; // taken for the end of the input: the rest of it is never read
        }
    }
}
