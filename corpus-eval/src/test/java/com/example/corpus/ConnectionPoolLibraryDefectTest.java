package com.example.corpus;

import com.zaxxer.hikari.HikariDataSource;
import io.agroal.api.AgroalDataSource;
import io.agroal.api.configuration.supplier.AgroalDataSourceConfigurationSupplier;
import io.agroal.api.security.NamePrincipal;
import io.agroal.api.security.SimplePassword;
import org.junit.jupiter.api.Test;
import org.vibur.dbcp.ViburDBCPDataSource;
import se.deversity.asynctest.AsyncTestRunner;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.corpus.LibraryDefectRuns.causeChain;
import static com.example.corpus.LibraryDefectRuns.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two connection pool defects from the async-findings hunt, with HikariCP 7.1.0 as the pool
 * that gets them right:
 *
 * <ul>
 *   <li>Agroal 3.3: closing a connection with an open transaction commits it, because the pool
 *       puts auto-commit back on (report 57, #1895).</li>
 *   <li>Vibur DBCP 26.0: closing a connection never rolls back, so the next borrower's commit
 *       makes the abandoned half permanent (report 60, #1898).</li>
 * </ul>
 *
 * <p>No detector names any of them; the tests assert what an application would notice. The
 * first two need no race: a transfer fails between its debit and its credit and is closed by
 * try-with-resources, which every pool must undo. The run supplies borrowers in parallel, as an
 * application would.
 */
class ConnectionPoolLibraryDefectTest {

    private static final AtomicInteger DATABASES = new AtomicInteger();
    private static final int TOTAL = 1_000_000;

    enum Pool { AGROAL, VIBUR, HIKARI }

    private static DataSource pool(Pool kind, String url, int size) {
        switch (kind) {
            case AGROAL:
                try {
                    return AgroalDataSource.from(new AgroalDataSourceConfigurationSupplier().connectionPoolConfiguration(p -> p
                            .maxSize(size).acquisitionTimeout(Duration.ofSeconds(30))
                            .connectionFactoryConfiguration(f -> f.jdbcUrl(url).autoCommit(true)
                                    .principal(new NamePrincipal("sa")).credential(new SimplePassword("")))));
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            case VIBUR:
                ViburDBCPDataSource vibur = new ViburDBCPDataSource();
                vibur.setJdbcUrl(url);
                vibur.setUsername("sa");
                vibur.setPassword("");
                vibur.setPoolInitialSize(1);
                vibur.setPoolMaxSize(size);
                vibur.setConnectionTimeoutInMs(30_000);
                vibur.start();
                return vibur;
            default:
                HikariDataSource hikari = new HikariDataSource();
                hikari.setJdbcUrl(url);
                hikari.setUsername("sa");
                hikari.setPassword("");
                hikari.setMaximumPoolSize(size);
                return hikari;
        }
    }

    private static void close(DataSource pool) throws Exception {
        ((AutoCloseable) pool).close();
    }

    private static int total(String url) throws SQLException {
        try (Connection c = DriverManager.getConnection(url, "sa", ""); Statement s = c.createStatement();
                ResultSet r = s.executeQuery("select sum(balance) from account")) {
            r.next();
            return r.getInt(1);
        }
    }

    /**
     * Every body moves one unit from account 1 to account 2 and fails between the two updates,
     * then borrows again and commits an unrelated row. The two balances must still add up.
     */
    private static void halfTransfers(Pool kind) throws Throwable {
        String url = "jdbc:h2:mem:pool" + DATABASES.incrementAndGet() + ";DB_CLOSE_DELAY=-1";
        try (Connection c = DriverManager.getConnection(url, "sa", ""); Statement s = c.createStatement()) {
            s.execute("create table account(id int primary key, balance int)");
            s.execute("create table audit(note varchar)");
            s.execute("insert into account values (1, " + TOTAL + "), (2, 0)");
        }
        DataSource pool = pool(kind, url, 1);
        try {
            AsyncTestRunner.run(config(4, 10).build(), () -> {
                try (Connection c = pool.getConnection(); Statement s = c.createStatement()) {
                    c.setAutoCommit(false);
                    s.executeUpdate("update account set balance = balance - 1 where id = 1");
                    throw new IllegalStateException("the receiving account is frozen");
                } catch (IllegalStateException refused) {
                    // the transfer failed before its credit; commit was never called
                }
                try (Connection c = pool.getConnection(); Statement s = c.createStatement()) {
                    c.setAutoCommit(false);
                    s.executeUpdate("insert into audit values ('unrelated')");
                    c.commit();
                }
                assertEquals(TOTAL, total(url), "half a transfer was committed");
            });
        } finally {
            close(pool);
        }
    }

    @Test
    void agroalCommitsTheTransactionItCloses() {
        Throwable thrown = assertThrows(Throwable.class, () -> halfTransfers(Pool.AGROAL));
        assertTrue(causeChain(thrown).contains("half a transfer was committed"), causeChain(thrown));
    }

    @Test
    void viburLendsTheOpenTransactionToTheNextBorrower() {
        Throwable thrown = assertThrows(Throwable.class, () -> halfTransfers(Pool.VIBUR));
        assertTrue(causeChain(thrown).contains("half a transfer was committed"), causeChain(thrown));
    }

    @Test
    void hikariRollsTheAbandonedTransactionBack() throws Throwable {
        halfTransfers(Pool.HIKARI);
    }

}
