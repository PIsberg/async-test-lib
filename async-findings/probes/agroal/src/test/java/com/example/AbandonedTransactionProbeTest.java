package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agroal.api.AgroalDataSource;
import io.agroal.api.configuration.supplier.AgroalDataSourceConfigurationSupplier;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Eight threads share a pool of three connections over H2 (auto-commit on, the default). Each body turns
 * auto-commit off and inserts a row; every second body then fails before its commit and closes the
 * connection, as try-with-resources does when an exception leaves the block. Invariant: only rows whose
 * commit returned are in the table. Unlike AgroalPoolProbeTest, no handle is closed twice, so the result
 * does not depend on agroal#229 (double close, fixed after 3.3).
 * -Dprobe.autoCommit=false configures the pool with auto-commit off instead.
 */
class AbandonedTransactionProbeTest {
    static AgroalDataSource pool;
    static final AtomicInteger bodies = new AtomicInteger(), committed = new AtomicInteger(), abandoned = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        boolean autoCommit = Boolean.parseBoolean(System.getProperty("probe.autoCommit", "true"));
        pool = AgroalDataSource.from(new AgroalDataSourceConfigurationSupplier().connectionPoolConfiguration(p -> p
                .maxSize(3)
                .acquisitionTimeout(Duration.ofSeconds(30))
                .connectionFactoryConfiguration(f -> f.jdbcUrl("jdbc:h2:mem:abandoned;DB_CLOSE_DELAY=-1").autoCommit(autoCommit))));
        try (Connection c = pool.getConnection(); Statement s = c.createStatement()) {
            s.execute("create table ledger(id int primary key, kept boolean not null)");
            if (!c.getAutoCommit()) c.commit();
        }
    }

    @AsyncTest(threads = 8, invocations = 100, timeoutMs = 120000)
    void transactionThatFailsBeforeItsCommit() throws Exception {
        int n = bodies.incrementAndGet();
        boolean fails = n % 2 == 1;
        try (Connection c = pool.getConnection()) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                s.execute("insert into ledger values (" + n + ", " + !fails + ")");
            }
            if (fails) {
                abandoned.incrementAndGet();   // the application threw here; close() runs, commit() never does
                return;
            }
            c.commit();
            committed.incrementAndGet();
        }
    }

    @AfterAll
    static void onlyCommittedRowsAreKept() throws Exception {
        long rows, neverCommitted;
        try (Connection c = pool.getConnection(); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("select count(*), count(case when not kept then 1 end) from ledger")) {
            r.next();
            rows = r.getLong(1);
            neverCommitted = r.getLong(2);
        } finally {
            pool.close();
        }
        System.out.println("RESULT bodies=" + bodies + " committed=" + committed + " abandoned=" + abandoned + " rows=" + rows + " neverCommittedRowsKept=" + neverCommitted);
        assertEquals(0, neverCommitted, "rows of transactions that never reached commit() are in the table");
        assertEquals(committed.get(), rows);
    }
}
