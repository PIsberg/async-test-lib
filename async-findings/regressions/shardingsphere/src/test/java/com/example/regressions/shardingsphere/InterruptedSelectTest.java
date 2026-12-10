package com.example.regressions.shardingsphere;

// caught-by #2007: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.shardingsphere.Runs.causeChain;
import static com.example.regressions.shardingsphere.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache ShardingSphere JDBC 5.5.3: a multi-shard {@code SELECT} run by a thread whose interrupt
 * flag is set returns part of the rows and no error (async-findings report 136, #2007; upstream
 * apache/shardingsphere#39399, fixed after 5.5.3 and unreleased when this was written).
 * {@code ExecutorEngine.getGroupResults} catches the {@code InterruptedException} of one group's
 * {@code Future.get()}, restores the flag and carries on, so every later {@code get()} throws at once
 * and its rows are dropped; the method returns what it has as success. The report saw 20 of 40
 * rows, and a short result in 162 of 200 {@code @AsyncTest} rounds with the agent off.
 *
 * <p>The invariant: a query either returns every row or fails. {@code t_order} holds
 * {@value #ROWS} rows over both storage units. Each of 4 workers sets its own interrupt flag, as a
 * cancelled task's thread has it, and selects every order; a round fails when a worker got fewer
 * rows and no exception. An {@code SQLException} is the correct refusal (the upstream fix throws
 * one) and passes. The runner stops at the first failing round, so the 100-round cap costs time
 * only when the defect does not show.
 *
 * <p>The twin runs the same interrupted workers and the same query, but each clears its flag
 * before calling the data source and sets it again afterwards, so the cancellation is still seen
 * by the caller and ShardingSphere never waits with the flag set. Every one of its 400 queries must
 * return all {@value #ROWS} rows, and every worker must leave with its flag set.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class InterruptedSelectTest {

    static final int ROWS = 40;
    private static final int THREADS = 4;

    private static DataSource ds;

    @BeforeAll
    static void fill() throws SQLException {
        ds = Shards.open();
        for (int i = 0; i < ROWS; i++) {
            Shards.insertOrder(ds, i); // user_id i: half the orders on each storage unit
        }
        assertEquals(ROWS, Shards.countOrders(ds), "orders stored");
    }

    @AfterAll
    static void close() throws Exception {
        Shards.close(ds);
    }

    /** Selects every order and returns how many rows came back. */
    private static int selectAll(Statement s) throws SQLException {
        try (ResultSet r = s.executeQuery("SELECT order_id FROM t_order")) {
            int n = 0;
            while (r.next()) {
                n++;
            }
            return n;
        }
    }

    private static void run(boolean clearFlagAroundQuery, int rounds, AtomicInteger complete, AtomicInteger flagKept)
            throws Throwable {
        Usefulness.run(config(THREADS, rounds).build(), () -> {
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                Thread.currentThread().interrupt(); // the worker's task was cancelled
                int rows;
                if (clearFlagAroundQuery) {
                    boolean interrupted = Thread.interrupted();
                    try {
                        rows = selectAll(s);
                    } finally {
                        if (interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                } else {
                    try {
                        rows = selectAll(s);
                    } catch (SQLException refused) {
                        return; // an interrupted query that fails is correct
                    }
                }
                if (rows != ROWS) {
                    throw new AssertionError("an interrupted SELECT over both shards returned " + rows + " of "
                            + ROWS + " rows and no error");
                }
                complete.incrementAndGet();
                if (Thread.currentThread().isInterrupted()) {
                    flagKept.incrementAndGet();
                }
            } finally {
                Thread.interrupted(); // the next round starts clean
            }
        });
    }

    @Test
    @Order(1)
    void clearingTheFlagAroundTheQueryReturnsEveryRow() throws Throwable {
        AtomicInteger complete = new AtomicInteger();
        AtomicInteger flagKept = new AtomicInteger();
        run(true, 100, complete, flagKept);
        assertEquals(THREADS * 100, complete.get(), "queries that returned all " + ROWS + " rows");
        assertEquals(THREADS * 100, flagKept.get(), "workers that left with their interrupt flag set");
    }

    @Test
    @Tag("async-finding-2007")
    @Order(2)
    void anInterruptedCallerGetsAShortResultAndNoError() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false, 100, new AtomicInteger(), new AtomicInteger()));
        assertTrue(causeChain(thrown).contains("an interrupted SELECT over both shards returned"), causeChain(thrown));
    }
}
