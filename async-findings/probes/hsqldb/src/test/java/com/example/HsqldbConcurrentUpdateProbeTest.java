package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** HSQLDB 2.7.4 in-memory, default transaction model. Invariants (autocommit): UPDATE v = v + 1 loses no increment; every INSERT of a unique key lands. */
class HsqldbConcurrentUpdateProbeTest {
    private String url;
    private final AtomicInteger updates = new AtomicInteger();
    private final AtomicInteger inserts = new AtomicInteger();
    private final AtomicInteger next = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();
    private final Map<String, StackTraceElement[]> firstByType = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        url = "jdbc:hsqldb:mem:p" + System.nanoTime();
        try (Connection c = DriverManager.getConnection(url, "SA", ""); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE counters (id INT PRIMARY KEY, v INT)");
            s.execute("CREATE TABLE rows_ (id INT PRIMARY KEY)");
            for (int i = 0; i < 4; i++) s.execute("INSERT INTO counters VALUES (" + i + ", 0)");
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        long sum;
        long rows;
        try (Connection c = DriverManager.getConnection(url, "SA", ""); Statement s = c.createStatement()) {
            try (ResultSet r = s.executeQuery("SELECT SUM(v) FROM counters")) { r.next(); sum = r.getLong(1); }
            try (ResultSet r = s.executeQuery("SELECT COUNT(*) FROM rows_")) { r.next(); rows = r.getLong(1); }
            s.execute("SHUTDOWN");
        }
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(8).map(String::valueOf).toList())));
        assertEquals(0, errors.get(), "statements that failed");
        assertEquals(updates.get(), sum, "increments");
        assertEquals(inserts.get(), rows, "inserted rows");
    }

    @AsyncTest(threads = 6, invocations = 200, detectAll = true, timeoutMs = 300_000)
    void updateAndInsert() {
        try (Connection c = DriverManager.getConnection(url, "SA", "")) {
            try (PreparedStatement p = c.prepareStatement("UPDATE counters SET v = v + 1 WHERE id = ?")) {
                p.setInt(1, ThreadLocalRandom.current().nextInt(4));
                if (p.executeUpdate() == 1) updates.incrementAndGet();
            }
            try (PreparedStatement p = c.prepareStatement("INSERT INTO rows_ VALUES (?)")) {
                p.setInt(1, next.incrementAndGet());
                if (p.executeUpdate() == 1) inserts.incrementAndGet();
            }
        } catch (Exception e) {
            errors.incrementAndGet();
            firstByType.putIfAbsent(String.valueOf(e), e.getStackTrace());
        }
    }
}
