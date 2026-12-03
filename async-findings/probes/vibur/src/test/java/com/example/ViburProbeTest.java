package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.vibur.dbcp.ViburDBCPDataSource;
import se.deversity.asynctest.AsyncTest;

/**
 * Vibur DBCP over H2 with its statement cache on. Every body borrows one of three connections and
 * checks that nobody else holds the same database session. Then, by turns: two threads run the same
 * SQL on that one connection and each must get its own answer; a transaction is left open when the
 * connection is closed and must reach neither the table nor the next borrower; one handle is closed from two threads.
 */
class ViburProbeTest {
    static final String URL = "jdbc:h2:mem:vibur;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000";
    static ViburDBCPDataSource pool;
    static ExecutorService helpers;
    static final Map<Integer, Integer> holders = new ConcurrentHashMap<>();
    static final AtomicInteger bodies = new AtomicInteger(), twoHolders = new AtomicInteger(), wrongAnswer = new AtomicInteger(),
            autoCommitOff = new AtomicInteger(), inherited = new AtomicInteger(), abandoned = new AtomicInteger(), closedTwice = new AtomicInteger(), queries = new AtomicInteger();
    static final Map<String, Integer> failures = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() throws Exception {
        pool = new ViburDBCPDataSource();
        pool.setJdbcUrl(URL);
        pool.setUsername("sa");
        pool.setPassword("");
        pool.setPoolInitialSize(1);
        pool.setPoolMaxSize(3);
        pool.setStatementCacheMaxSize(20);
        pool.start();
        try (Connection c = pool.getConnection(); Statement s = c.createStatement()) {
            s.execute("create table work(body int)");
            if (!c.getAutoCommit()) c.commit();
        }
        helpers = Executors.newFixedThreadPool(16);
    }

    static void ask(Connection connection, int value) {
        try (PreparedStatement statement = connection.prepareStatement("select cast(? as int)")) {
            statement.setInt(1, value);
            try (ResultSet result = statement.executeQuery()) {
                result.next();
                queries.incrementAndGet();
                if (result.getInt(1) != value) wrongAnswer.incrementAndGet();
            }
        } catch (Exception e) {
            failures.merge("query: " + String.valueOf(e.getMessage()).replaceAll("\\d+", "N"), 1, Integer::sum);
        }
    }

    static long rows(Connection connection) throws Exception {
        try (Statement s = connection.createStatement(); ResultSet r = s.executeQuery("select count(*) from work")) {
            r.next();
            return r.getLong(1);
        }
    }

    static int session(Connection connection) throws Exception {
        try (Statement s = connection.createStatement(); ResultSet r = s.executeQuery("select session_id()")) {
            r.next();
            return r.getInt(1);
        }
    }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 180000)
    void borrowUseReturn() {
        int n = bodies.incrementAndGet();
        try {
            Connection connection = pool.getConnection();
            int session = session(connection);
            if (holders.merge(session, 1, Integer::sum) != 1) twoHolders.incrementAndGet();
            if (!connection.getAutoCommit()) autoCommitOff.incrementAndGet();
            if (rows(connection) > 0) inherited.incrementAndGet();   // nothing is ever committed here
            if (n % 3 == 0) {
                CompletableFuture<Void> other = CompletableFuture.runAsync(() -> {
                    for (int i = 0; i < 20; i++) ask(connection, -n * 100 - i);
                }, helpers);
                for (int i = 0; i < 20; i++) ask(connection, n * 100 + i);
                other.join();
            } else if (n % 3 == 1) {
                connection.setAutoCommit(false);
                try (Statement s = connection.createStatement()) {
                    s.execute("insert into work values(" + n + ")");
                }
                abandoned.incrementAndGet();
            }
            holders.merge(session, -1, Integer::sum);
            if (n % 3 == 2) {
                CompletableFuture<Void> other = CompletableFuture.runAsync(() -> close(connection), helpers);
                close(connection);
                other.join();
                closedTwice.incrementAndGet();
            } else {
                close(connection);
            }
        } catch (Exception e) {
            failures.merge(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).replaceAll("\\d+", "N"), 1, Integer::sum);
        }
    }

    static void close(Connection connection) {
        try {
            connection.close();
        } catch (Exception e) {
            failures.merge("close: " + String.valueOf(e.getMessage()).replaceAll("\\d+", "N"), 1, Integer::sum);
        }
    }

    @AfterAll
    static void verify() throws Exception {
        long committed;
        try (Connection outside = java.sql.DriverManager.getConnection(URL, "sa", "")) {
            committed = rows(outside);
        }
        System.out.println("PROBE vibur bodies=" + bodies + " twoHolders=" + twoHolders + " queries=" + queries + " wrongAnswers=" + wrongAnswer
                + " abandonedTransactions=" + abandoned + " abandonedRowsCommitted=" + committed + " closedFromTwoThreads=" + closedTwice
                + " autoCommitOffOnBorrow=" + autoCommitOff + " borrowedWithOthersUncommittedRows=" + inherited + " failures=" + failures);
        pool.close();
        helpers.shutdownNow();
        assertEquals(0, twoHolders.get(), "one session lent to two borrowers");
        assertEquals(0, wrongAnswer.get(), "a thread read another thread's answer");
        assertEquals(0, committed, "an abandoned transaction was committed");
        assertEquals(0, inherited.get(), "a borrower inherited another's open transaction");
    }
}
