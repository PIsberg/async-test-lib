package com.example;

import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.jboss.logmanager.ExtLogRecord;
import org.jboss.logmanager.handlers.AsyncHandler;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers publish to one AsyncHandler with a counting nested handler; the handler is closed at the end. */
class AsyncCloseTest {
    static final AtomicLong published = new AtomicLong(), delivered = new AtomicLong();
    static final AsyncHandler async = new AsyncHandler(1_000_000);

    static {
        async.addHandler(new Handler() {
            @Override public void publish(LogRecord r) { delivered.incrementAndGet(); }
            @Override public void flush() { }
            @Override public void close() { }
        });
    }

    @AsyncTest(threads = 8, invocations = 2000, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void publish() {
        async.publish(new ExtLogRecord(Level.INFO, "m", "x"));
        published.incrementAndGet();
    }

    @AfterAll
    static void report() {
        async.close();
        System.out.println("RESULT published=" + published + " delivered before close returned=" + delivered);
    }
}
