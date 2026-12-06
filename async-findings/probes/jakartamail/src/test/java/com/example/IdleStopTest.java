package com.example;

import jakarta.mail.Session;
import java.util.Properties;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.angus.mail.imap.IdleManager;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers each create an IdleManager on an executor that starts the select task 50 ms late, call stop() at once, and check isRunning() later. */
class IdleStopTest {
    static final Session session = Session.getInstance(new Properties());
    static final AtomicLong stopped = new AtomicLong(), stuck = new AtomicLong();

    @AsyncTest(threads = 8, invocations = 10, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
    void stopBeforeStart() throws Exception {
        Executor late = r -> { var t = new Thread(() -> { try { Thread.sleep(50); } catch (InterruptedException e) { } r.run(); }, "idle-late"); t.setDaemon(true); t.start(); };
        var mgr = new IdleManager(session, late);
        mgr.stop();
        Thread.sleep(300);
        if (mgr.isRunning()) stuck.incrementAndGet(); else stopped.incrementAndGet();
    }

    @AfterAll
    static void report() { System.out.println("RESULT stopped=" + stopped + " still running after stop()=" + stuck); }
}
