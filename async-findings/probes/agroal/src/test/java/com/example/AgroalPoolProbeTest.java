package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agroal.api.AgroalDataSource;
import io.agroal.api.configuration.supplier.AgroalDataSourceConfigurationSupplier;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Three connections for eight threads over H2. A physical connection must never have two holders, a
 * borrower must find auto-commit on and nothing uncommitted, and every third body has two threads
 * close the same handle at once.
 */
class AgroalPoolProbeTest {
    static AgroalDataSource pool;
    static final Map<Integer, Thread> holders = new ConcurrentHashMap<>();
    static final AtomicInteger bodies = new AtomicInteger(), shared = new AtomicInteger(), dirtyAutoCommit = new AtomicInteger(),
            doubleCloses = new AtomicInteger(), committed = new AtomicInteger(), rolledBack = new AtomicInteger(), abandoned = new AtomicInteger();
    static final Map<String, Integer> failures = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() throws Exception {
        pool = AgroalDataSource.from(new AgroalDataSourceConfigurationSupplier().connectionPoolConfiguration(p -> p
                .maxSize(3)
                .acquisitionTimeout(Duration.ofSeconds(30))
                .connectionFactoryConfiguration(f -> f.jdbcUrl("jdbc:h2:mem:agroal;DB_CLOSE_DELAY=-1").autoCommit(true))));
        try (Connection c = pool.getConnection(); Statement s = c.createStatement()) {
            s.execute("create table ledger(id int primary key, amount int not null)");
        }
    }

    static int session(Connection c) throws Exception {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("select session_id()")) {
            r.next();
            return r.getInt(1);
        }
    }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 120000)
    void borrowWorkReturn() {
        int n = bodies.incrementAndGet();
        try {
            Connection c = pool.getConnection();
            int id = session(c);
            if (holders.putIfAbsent(id, Thread.currentThread()) != null) shared.incrementAndGet();
            if (!c.getAutoCommit()) dirtyAutoCommit.incrementAndGet();
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                s.execute("insert into ledger values (" + n + ", " + (n % 4) + ")");
            }
            Thread.yield();
            if (n % 4 == 0) {
                c.rollback();
                rolledBack.incrementAndGet();
            } else if (n % 4 == 1) {
                abandoned.incrementAndGet();          // returned with the insert neither committed nor rolled back
            } else {
                c.commit();
                committed.incrementAndGet();
            }
            holders.remove(id, Thread.currentThread());
            if (n % 3 == 0) {
                Thread other = Thread.ofPlatform().start(() -> close(c));
                close(c);
                other.join();
                doubleCloses.incrementAndGet();
            } else {
                c.close();
            }
        } catch (Exception e) {
            failures.merge(e.getClass().getSimpleName() + ": " + e.getMessage(), 1, Integer::sum);
        }
    }

    static void close(Connection c) {
        try {
            c.close();
        } catch (Exception e) {
            failures.merge("close " + e.getClass().getSimpleName() + ": " + e.getMessage(), 1, Integer::sum);
        }
    }

    @AfterAll
    static void verify() throws Exception {
        long rows, uncommittedRows;
        try (Connection c = pool.getConnection(); Statement s = c.createStatement()) {
            try (ResultSet r = s.executeQuery("select count(*), count(case when mod(id, 4) in (0, 1) then 1 end) from ledger")) {
                r.next();
                rows = r.getLong(1);
                uncommittedRows = r.getLong(2);
            }
        }
        System.out.println("PROBE agroal bodies=" + bodies + " committed=" + committed + " rows=" + rows + " rowsThatWereNeverCommitted=" + uncommittedRows
                + " rolledBack=" + rolledBack + " abandoned=" + abandoned + " doubleCloses=" + doubleCloses + " twoHolders=" + shared
                + " autoCommitOffOnBorrow=" + dirtyAutoCommit + " failures=" + failures);
        pool.close();
        assertEquals(0, shared.get(), "a physical connection had two holders");
        assertEquals(0, dirtyAutoCommit.get(), "borrowed with auto-commit off");
        assertEquals(0, uncommittedRows, "an abandoned or rolled-back insert was kept");
        assertEquals(committed.get(), rows);
    }
}
