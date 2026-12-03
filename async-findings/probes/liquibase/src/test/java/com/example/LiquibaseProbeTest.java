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
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.AfterEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Several data sources of one application update the same empty database at once: each changeset is
 * applied exactly once and every caller returns normally.
 */
class LiquibaseProbeTest {
    static final int THREADS = 4;
    final AtomicInteger bodies = new AtomicInteger();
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
            } catch (Exception e) {
                wrong++;
            }
        }
        System.out.println("PROBE bodies=" + bodies + " databases=" + urls.size() + " databasesWrong=" + wrong + " errors=" + errors + " " + failures);
        assertEquals(0, wrong, "a changeset was applied more or less than once");
        assertEquals(0, errors.get(), "update threw");
    }

    @AsyncTest(threads = THREADS, invocations = 15, detectAll = true, timeoutMs = 600_000)
    void body() {
        int n = bodies.getAndIncrement();
        String url = "jdbc:h2:mem:round" + (n / THREADS) + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000";
        urls.add(url);
        try (Connection c = DriverManager.getConnection(url, "sa", "");
                Liquibase liquibase = new Liquibase("changelog.sql", new ClassLoaderResourceAccessor(),
                        DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c)))) {
            liquibase.update("");
        } catch (Throwable t) {
            errors.incrementAndGet();
            Throwable r = t;
            while (r.getCause() != null) r = r.getCause();
            String key = r.getClass().getSimpleName() + ": " + String.valueOf(r.getMessage()).replaceAll("\\s+", " ").replaceAll("^(.{0,140}).*", "$1");
            if (failures.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet() < 2) t.printStackTrace(System.out);
        }
    }
}
