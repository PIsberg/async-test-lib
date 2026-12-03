package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Several application instances start at once and migrate the same empty database: every migration is
 * applied exactly once and every caller returns normally.
 */
class FlywayProbeTest {
    static final int THREADS = 6;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger applied = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();
    final Map<String, AtomicInteger> failures = new ConcurrentHashMap<>();
    final Set<String> urls = ConcurrentHashMap.newKeySet();

    @AfterEach
    void check() throws Exception {
        int wrong = 0;
        for (String url : urls) {
            try (Connection c = DriverManager.getConnection(url, "sa", ""); Statement s = c.createStatement();
                    ResultSet r = s.executeQuery("select count(*), count(distinct step) from ledger")) {
                r.next();
                if (r.getInt(1) != 3 || r.getInt(2) != 3) wrong++;
            }
        }
        System.out.println("PROBE bodies=" + bodies + " databases=" + urls.size() + " migrationsReported=" + applied + " databasesWrong=" + wrong + " errors=" + errors + " " + failures);
        assertEquals(0, wrong, "a migration was applied more or less than once");
        assertEquals(urls.size() * 3, applied.get(), "callers report a different number of migrations than exist");
        assertEquals(0, errors.get(), "migrate threw");
    }

    @AsyncTest(threads = THREADS, invocations = 40, detectAll = true, timeoutMs = 600_000)
    void body() {
        int n = bodies.getAndIncrement();
        String url = "jdbc:h2:mem:round" + (n / THREADS) + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000";
        urls.add(url);
        try {
            applied.addAndGet(Flyway.configure().dataSource(url, "sa", "").load().migrate().migrationsExecuted);
        } catch (Throwable t) {
            errors.incrementAndGet();
            failures.computeIfAbsent(t.getClass().getSimpleName(), k -> new AtomicInteger()).incrementAndGet();
            if (errors.get() < 3) t.printStackTrace(System.out);
        }
    }
}
