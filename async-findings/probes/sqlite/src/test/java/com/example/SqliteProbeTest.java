package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** One connection per body to one WAL database file, plus one shared connection used from every thread: no lost row, no wrong read. */
class SqliteProbeTest {
    String url;
    Connection shared;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        Path f = Files.createTempFile("probe", ".db");
        f.toFile().deleteOnExit();
        url = "jdbc:sqlite:" + f.toAbsolutePath() + "?busy_timeout=30000&journal_mode=WAL";
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            s.execute("create table t(id integer primary key, v text)");
            s.execute("create table sh(id integer primary key, v text)");
        }
        shared = DriverManager.getConnection(url);
    }

    @AfterEach
    void check() throws Exception {
        int own, sh;
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            ResultSet r = s.executeQuery("select count(*) from t");
            r.next();
            own = r.getInt(1);
            r = s.executeQuery("select count(*) from sh");
            r.next();
            sh = r.getInt(1);
        }
        shared.close();
        System.out.println("PROBE bodies=" + bodies + " rows=" + own + " sharedRows=" + sh + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, wrong.get(), "a read returned the wrong row");
        assertEquals(bodies.get(), own - errors.get() * 0, "per-connection rows lost");
        assertEquals(bodies.get(), sh, "shared-connection rows lost");
        assertEquals(0, errors.get(), "a call threw");
    }

    @AsyncTest(threads = 6, invocations = 30, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            try (Connection c = DriverManager.getConnection(url)) {
                try (PreparedStatement p = c.prepareStatement("insert into t(id, v) values(?, ?)")) {
                    p.setInt(1, n);
                    p.setString(2, "v" + n);
                    p.executeUpdate();
                }
                try (PreparedStatement p = c.prepareStatement("select v from t where id = ?")) {
                    p.setInt(1, n);
                    ResultSet r = p.executeQuery();
                    if (!r.next() || !r.getString(1).equals("v" + n)) wrong.incrementAndGet();
                }
            }
            synchronized (this) {
                // the driver documents a Connection as usable from several threads only one call at a time, so serialise whole statements
                try (PreparedStatement p = shared.prepareStatement("insert into sh(id, v) values(?, ?)")) {
                    p.setInt(1, n);
                    p.setString(2, "s" + n);
                    p.executeUpdate();
                }
            }
        } catch (Throwable e) {
            errors.incrementAndGet();
            if (errors.get() < 4) System.out.println("PROBE error " + e);
        }
    }
}
