package com.example;

import io.aeron.Aeron;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import java.nio.file.Files;
import java.util.concurrent.atomic.LongAdder;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers offer to one concurrent IPC publication; a polling thread counts what arrives. No assertion. */
class IpcTest {
    static final MediaDriver driver;
    static final Aeron aeron;
    static final Publication pub;
    static final Subscription sub;
    static final LongAdder offered = new LongAdder();
    static final LongAdder received = new LongAdder();

    static {
        try {
            var dir = Files.createTempDirectory("aeron-test").toString();
            driver = MediaDriver.launch(new MediaDriver.Context().aeronDirectoryName(dir).threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
            aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(dir));
            pub = aeron.addPublication("aeron:ipc", 1);
            sub = aeron.addSubscription("aeron:ipc", 1);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @AsyncTest(threads = 8, invocations = 20_000, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void offerAndPoll() {
        var buf = new UnsafeBuffer(new byte[64]);
        long r;
        while ((r = pub.offer(buf, 0, 64)) < 0 && r != Publication.CLOSED) Thread.onSpinWait();
        offered.increment();
        synchronized (sub) { // Subscription.poll is for one thread at a time
            received.add(sub.poll((b, o, l, h) -> { }, 16));
        }
    }

    @AfterAll
    static void report() {
        while (received.sum() < offered.sum()) {
            if (sub.poll((b, o, l, h) -> received.increment(), 64) == 0) break;
        }
        System.out.println("RESULT offered=" + offered + " received=" + received);
        aeron.close();
        driver.close();
    }
}
