package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** One connection per body to one in-memory Derby database: no lost row, no wrong read, an identity counter that never repeats. */
class DerbyProbeTest {
    static final String URL = "jdbc:derby:memory:probe";
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        try (Connection c = DriverManager.getConnection(URL + ";create=true"); Statement s = c.createStatement()) {
            s.execute("create table t(id int generated always as identity primary key, n int, v varchar(40))");
        }
    }

    @AfterEach
    void check() throws Exception {
        int rows, distinctIds;
        try (Connection c = DriverManager.getConnection(URL); Statement s = c.createStatement()) {
            ResultSet r = s.executeQuery("select count(*), count(distinct id) from t");
            r.next();
            rows = r.getInt(1);
            distinctIds = r.getInt(2);
        }
        try { DriverManager.getConnection(URL + ";drop=true"); } catch (Exception expected) { /* a successful drop reports an exception by design */ }
        System.out.println("PROBE bodies=" + bodies + " rows=" + rows + " distinctIds=" + distinctIds + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, wrong.get(), "a read returned the wrong row");
        assertEquals(0, errors.get(), "a call threw");
        assertEquals(bodies.get(), rows, "rows lost");
        assertEquals(rows, distinctIds, "identity value repeated");
    }

    @AsyncTest(threads = 6, invocations = 30, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try (Connection c = DriverManager.getConnection(URL)) {
            try (PreparedStatement p = c.prepareStatement("insert into t(n, v) values(?, ?)")) {
                p.setInt(1, n);
                p.setString(2, "v" + n);
                p.executeUpdate();
            }
            try (PreparedStatement p = c.prepareStatement("select v from t where n = ?")) {
                p.setInt(1, n);
                ResultSet r = p.executeQuery();
                if (!r.next() || !r.getString(1).equals("v" + n)) wrong.incrementAndGet();
            }
        } catch (Throwable e) {
            errors.incrementAndGet();
            if (errors.get() < 4) System.out.println("PROBE error " + e);
        }
    }
}
