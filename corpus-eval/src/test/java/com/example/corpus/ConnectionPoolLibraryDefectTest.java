package com.example.corpus;

// caught-by #1895: SPEC SequentialSpec.cleanLoans
// caught-by #1896: INVARIANT each borrower after the closes gets a working, unshared session
// caught-by #1898: SPEC SequentialSpec.cleanLoans

import com.zaxxer.hikari.HikariDataSource;
import io.agroal.api.AgroalDataSource;
import io.agroal.api.configuration.supplier.AgroalDataSourceConfigurationSupplier;
import io.agroal.api.security.NamePrincipal;
import io.agroal.api.security.SimplePassword;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.vibur.dbcp.ViburDBCPDataSource;
import se.deversity.asynctest.OperationHistory;
import se.deversity.asynctest.SequentialSpec;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static com.example.corpus.LibraryDefectRuns.causeChain;
import static com.example.corpus.LibraryDefectRuns.config;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Three connection pool defects from the async-findings hunt, with HikariCP 7.1.0 as the pool
 * that gets them right:
 *
 * <ul>
 *   <li>Agroal 3.3: closing a connection with an open transaction commits it, because the pool
 *       puts auto-commit back on (report 57, #1895).</li>
 *   <li>Vibur DBCP 26.0: closing a connection never rolls back, so the next borrower's commit
 *       makes the abandoned half permanent (report 60, #1898).</li>
 *   <li>Agroal 3.3: two threads closing one handle at once race in {@code ConnectionWrapper.close}
 *       (a check, then a separate write), and the pool goes on to lend a connection that two
 *       borrowers share, or one whose database session is already closed (report 57, #1896;
 *       upstream agroal#229, fixed after 3.3).</li>
 * </ul>
 *
 * <p>No detector names any of them; the tests assert what an application would notice. The
 * first two need no race: a transfer fails between its debit and its credit and is closed, which
 * every pool must undo. Each lend is recorded with what a probe saw through the borrowed
 * connection, whether the balances still add up, and checked against
 * {@code SequentialSpec.cleanLoans(1)} (#1941): Vibur lends the open debit, Agroal has committed
 * it, and HikariCP rolled it back. The run supplies borrowers in parallel, as an
 * application would. The double close does need the race: every worker of a round closes the same
 * handle at once, then they all borrow and compare sessions. {@link ConnectionPoolLoansTest} judges
 * that one by the ready-made pool rules.
 */
class ConnectionPoolLibraryDefectTest {

    private static final AtomicInteger DATABASES = new AtomicInteger();
    private static final int TOTAL = 1_000_000;

    enum Pool { AGROAL, VIBUR, HIKARI }

    static DataSource pool(Pool kind, String url, int size) {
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

    /** Closes the pool and drops its in-memory database, without hiding a failure of the run. */
    static void close(DataSource pool, String url, Throwable failure) throws Throwable {
        try {
            ((AutoCloseable) pool).close();
            try (Connection c = DriverManager.getConnection(url, "sa", ""); Statement s = c.createStatement()) {
                s.execute("shutdown");
            }
        } catch (Exception e) {
            if (failure == null) {
                throw e;
            }
            failure.addSuppressed(e);
        }
        if (failure != null) {
            throw failure;
        }
    }

    /** {@return the sum of the balances as {@code c} sees them, its own open transaction included} */
    private static int total(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("select sum(balance) from account")) {
            r.next();
            return r.getInt(1);
        }
    }

    /** Borrows a connection, recorded with whether the balances add up through it when it is lent. */
    private static Connection borrow(OperationHistory<DataSource> history, DataSource pool) {
        SequentialSpec.Lent lent = history.call("borrow", null, () -> {
            try {
                Connection c = pool.getConnection();
                return new SequentialSpec.Lent(c, total(c) == TOTAL);
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        });
        return (Connection) lent.item();
    }

    /** Closes {@code c}, recorded as giving it back. */
    private static void giveBack(OperationHistory<DataSource> history, Connection c) {
        history.run("giveBack", c, () -> {
            try {
                c.close();
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /**
     * Every body moves one unit from account 1 to account 2 and fails between the two updates,
     * then borrows again and commits an unrelated row. Every connection lent must see the two
     * balances add up.
     */
    private static void halfTransfers(Pool kind) throws Throwable {
        String url = "jdbc:h2:mem:pool" + DATABASES.incrementAndGet() + ";DB_CLOSE_DELAY=-1";
        try (Connection c = DriverManager.getConnection(url, "sa", ""); Statement s = c.createStatement()) {
            s.execute("create table account(id int primary key, balance int)");
            s.execute("create table audit(note varchar)");
            s.execute("insert into account values (1, " + TOTAL + "), (2, 0)");
        }
        DataSource pool = pool(kind, url, 1);
        OperationHistory<DataSource> history = OperationHistory.of(() -> pool);
        Throwable failure = null;
        try {
            LibraryDefectRuns.run(config(4, 10).build(), () -> {
                Connection transfer = borrow(history, pool);
                try (Statement s = transfer.createStatement()) {
                    transfer.setAutoCommit(false);
                    s.executeUpdate("update account set balance = balance - 1 where id = 1");
                    throw new IllegalStateException("the receiving account is frozen");
                } catch (IllegalStateException refused) {
                    // the transfer failed before its credit; commit was never called
                } finally {
                    giveBack(history, transfer);
                }
                Connection audit = borrow(history, pool);
                try (Statement s = audit.createStatement()) {
                    audit.setAutoCommit(false);
                    s.executeUpdate("insert into audit values ('unrelated')");
                    audit.commit();
                } finally {
                    giveBack(history, audit);
                }
            });
            history.assertLinearizable(SequentialSpec.cleanLoans(1));
        } catch (Throwable t) {
            failure = t;
        }
        close(pool, url, failure);
    }

    @Test
    @Tag("async-finding-1895")
    void agroalCommitsTheTransactionItCloses() {
        Throwable thrown = assertThrows(Throwable.class, () -> halfTransfers(Pool.AGROAL));
        assertTrue(causeChain(thrown).contains("is not linearizable"), causeChain(thrown));
    }

    @Test
    @Tag("async-finding-1898")
    void viburLendsTheOpenTransactionToTheNextBorrower() {
        Throwable thrown = assertThrows(Throwable.class, () -> halfTransfers(Pool.VIBUR));
        assertTrue(causeChain(thrown).contains("is not linearizable"), causeChain(thrown));
    }

    @Test
    void hikariRollsTheAbandonedTransactionBack() throws Throwable {
        halfTransfers(Pool.HIKARI);
    }

    static int session(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("select session_id()")) {
            r.next();
            return r.getInt(1);
        }
    }

    /**
     * Each round the first worker borrows a handle and every worker closes it at once; then each
     * worker borrows a connection of its own and holds it until all have one. Each must work, and no
     * two may share a database session.
     */
    private static void doubleCloses(boolean serialized) throws Throwable {
        int threads = 6;
        String url = "jdbc:h2:mem:pool" + DATABASES.incrementAndGet() + ";DB_CLOSE_DELAY=-1";
        DataSource pool = pool(Pool.AGROAL, url, threads);
        Map<Integer, Connection> handles = new ConcurrentHashMap<>();
        Map<Integer, Thread> holders = new ConcurrentHashMap<>();
        AtomicInteger bodies = new AtomicInteger();
        Lock lock = new ReentrantLock();
        Throwable failure = null;
        try {
            LibraryDefectRuns.run(config(threads, serialized ? 30 : 150).build(), () -> {
                int round = bodies.getAndIncrement() / threads;
                Connection handle = handles.computeIfAbsent(round, r -> {
                    try {
                        return pool.getConnection();
                    } catch (SQLException e) {
                        throw new IllegalStateException(e);
                    }
                });
                LibraryDefectRuns.meet(); // every worker of the round has the handle
                if (serialized) {
                    lock.lock();
                }
                try {
                    handle.close();
                } catch (SQLException alreadyClosed) {
                    // a close that loses to another one may say so
                } finally {
                    if (serialized) {
                        lock.unlock();
                    }
                }
                LibraryDefectRuns.meet(); // every close has returned
                try (Connection mine = pool.getConnection()) {
                    int session = session(mine);
                    Thread other = holders.putIfAbsent(session, Thread.currentThread());
                    assertNull(other, "two borrowers hold database session " + session);
                    LibraryDefectRuns.meet(); // all hold their connection at once
                    holders.remove(session, Thread.currentThread());
                } catch (SQLException broken) {
                    // borrowing, using or returning: a pool undamaged by the closes does none of these wrong
                    throw new AssertionError("the pool lent a closed connection after a concurrent close", broken);
                }
            });
        } catch (Throwable t) {
            failure = t;
        }
        close(pool, url, failure);
    }

    /**
     * The closes overlap by chance: a run of 150 rounds missed the race about once in 22 (#2067),
     * and a miss fails this required corpus check for a bug that simply did not fire. Up to three
     * runs, stopping at the first that breaks, bring that to about one in 10,000 and cost nothing
     * when the first run fires, which it almost always does. The serialized twin below still has to
     * pass every round of its one run.
     */
    @Test
    @Tag("async-finding-1896")
    void agroalLendsABrokenOrSharedConnectionAfterAConcurrentClose() {
        Throwable thrown = null;
        for (int run = 0; run < 3 && thrown == null; run++) {
            try {
                doubleCloses(false);
            } catch (Throwable t) {
                thrown = t;
            }
        }
        assertNotNull(thrown, "three runs of concurrent closes never broke the Agroal pool");
        String chain = causeChain(thrown);
        assertTrue(chain.contains("two borrowers hold") || chain.contains("lent a closed connection"), chain);
    }

    @Test
    void agroalClosedOneAtATimeLendsEachConnectionOnce() throws Throwable {
        doubleCloses(true);
    }
}
