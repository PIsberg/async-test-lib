package com.example;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/** The shape of Snmp.send: a timed wait inside a while loop whose condition also computes the time left. Correct code. */
class WaitLoopTest {
    static final ScheduledExecutorService replies = Executors.newScheduledThreadPool(2);

    static final class Box {
        private Object value;

        synchronized void put(Object v) {
            value = v;
            notifyAll();
        }

        synchronized Object get() {
            return value;
        }
    }

    @AsyncTest(threads = 8, invocations = 50, detectAll = true)
    void waitForTheReply() throws InterruptedException {
        var box = new Box();
        synchronized (box) {
            replies.schedule(() -> box.put("reply"), 5, TimeUnit.MILLISECONDS);
            long stop = System.nanoTime() + 1_000_000_000L;
            long left;
            while (box.get() == null && (left = (stop - System.nanoTime()) / 1_000_000) > 0) {
                box.wait(left);
            }
        }
    }

    @AfterAll
    static void stop() {
        replies.shutdown();
    }
}
