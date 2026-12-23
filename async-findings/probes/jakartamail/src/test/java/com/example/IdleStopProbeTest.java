package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import jakarta.mail.Session;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.LongAdder;
import org.eclipse.angus.mail.imap.IdleManager;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/**
 * 8 threads at once each create an IdleManager on their own cached thread pool and stop it right away, the way an
 * application that shuts down early would. 300 ms later no manager may still be running. Fails on 2.0.5.
 */
class IdleStopProbeTest {
    static final Session session = Session.getInstance(new Properties());
    static final LongAdder stopped = new LongAdder(), stillRunning = new LongAdder();

    @AsyncTest(threads = 8, invocations = 10, timeoutMs = 120_000, useVirtualThreads = false)
    void stopRightAfterCreate() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "idle-select");
            t.setDaemon(true);
            return t;
        });
        IdleManager manager = new IdleManager(session, pool);
        manager.stop();
        Thread.sleep(300);
        if (manager.isRunning()) {
            stillRunning.increment();
            manager.stop(); // a second stop() ends the select thread the first one left behind
        } else {
            stopped.increment();
        }
        pool.shutdown();
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT stopped=" + stopped + " still running 300 ms after stop()=" + stillRunning);
        assertEquals(0, stillRunning.sum(), "managers still running after stop()");
    }
}
