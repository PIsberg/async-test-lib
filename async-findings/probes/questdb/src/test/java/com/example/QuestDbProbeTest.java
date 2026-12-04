package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Threads insert into and read from one WAL table of an in-process server. */
class QuestDbProbeTest {
    static Db db;
    static final AtomicInteger acked = new AtomicInteger();
    @BeforeAll
    static void start() throws Exception {
        db = Db.start();
        try (Connection c = db.connect()) {
            Plain.create(c, "probe", "WAL", "");
        }
    }

    @AsyncTest(threads = 6, invocations = 30, timeoutMs = 600_000)
    void insertAndCount() throws Exception {
        // A virtual worker is a fresh thread per body execution, so the connection is per execution too.
        try (Connection c = db.connect()) {
            Db.exec(c, "insert into probe (ts, w, i, s, extra) values (now(), 1, 1, 's" + System.nanoTime() % 41 + "', 1)");
            acked.incrementAndGet();
            Db.one(c, "select count() from probe");
        }
    }

    @AfterAll
    static void everyAcknowledgedRowIsThere() throws Exception {
        try (Db server = db; Connection c = server.connect()) {
            assertTrue(Db.applied(c, "probe"), "table applied");
            long rows = Db.one(c, "select count() from probe");
            System.out.println("acked=" + acked.get() + " rows=" + rows);
            assertEquals(acked.get(), rows);
        }
    }
}
