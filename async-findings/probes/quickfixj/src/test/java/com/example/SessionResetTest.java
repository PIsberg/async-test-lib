package com.example;

import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import quickfix.Session;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;

/** One session with a FileStore and no connection, shared by the threads. After each round the store is checked. */
class SessionResetTest {
    static Session sending, resetting;
    final AtomicInteger roles = new AtomicInteger();
    Session used;

    @BeforeAll
    static void open() {
        sending = Sessions.create("file");
        resetting = Sessions.create("file");
    }

    private void send() {
        for (int n = 0; n < 20; n++) {
            long t0 = System.nanoTime();
            used.send(Fix.order("o" + roles.get() + "-" + n));
            long ms = (System.nanoTime() - t0) / 1_000_000;
            longestSendMs.accumulateAndGet(ms, Math::max);
        }
    }

    /** Control: the same sends with nothing resetting. */
    @AsyncTest(threads = 8, invocations = 200, timeoutMs = 120_000, useVirtualThreads = false)
    void sendOnly() {
        used = sending;
        send();
    }

    /** One of the threads resets the session, as ResetOnDisconnect or the session schedule do, while the others send. */
    @AsyncTest(threads = 8, invocations = 200, timeoutMs = 120_000, useVirtualThreads = false)
    void sendWhileReset() {
        used = resetting;
        if (roles.getAndIncrement() % 8 == 0) {
            Thread.yield();
            resetting.reset();
        } else send();
    }

    @AfterEachInvocation
    void everyNumberHoldsItsMessage() throws Exception {
        String wrong = Sessions.check(used);
        used.reset();
        if (!Boolean.getBoolean("count")) assertNull(wrong); // -Dcount=true: go on, and print how many rounds were damaged
        else {
            checked++;
            if (wrong != null) damaged++;
        }
    }

    static int checked, damaged;
    /** The sender lock is taken and released inside send(), so no hold of it can be longer than this. */
    static final java.util.concurrent.atomic.AtomicLong longestSendMs = new java.util.concurrent.atomic.AtomicLong();

    @AfterAll
    static void report() {
        if (checked > 0) System.out.println("RESULT rounds checked " + checked + ", store damaged after " + damaged + ", longest send() " + longestSendMs.get() + " ms");
    }
}
