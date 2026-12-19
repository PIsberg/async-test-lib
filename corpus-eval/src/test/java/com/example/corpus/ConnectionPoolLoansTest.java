package com.example.corpus;

import com.example.corpus.ConnectionPoolLibraryDefectTest.Pool;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.OperationHistory;
import se.deversity.asynctest.SequentialSpec;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static com.example.corpus.LibraryDefectRuns.config;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The ready-made pool rules on real connection pools (#1744): Agroal 3.3, whose handle breaks when two
 * threads close it at once (#1896), and HikariCP 7.1.0, which takes the same closes. The finding itself is
 * pinned in {@link ConnectionPoolLibraryDefectTest}. This class measures the rules, so it is not one of the
 * defect classes the usefulness comparison counts.
 */
class ConnectionPoolLoansTest {

    private static final AtomicInteger DATABASES = new AtomicInteger();
    private static final int BORROWERS = 6;

    /**
     * Each round six workers close one handle at once and then borrow. Each lend is recorded as the database session behind the wrapper, since a pool hands out
     * a new wrapper per borrow, and as clean when the connection works.
     *
     * @param result what a lend is recorded as: the whole lend for {@code cleanLoans}, its item for {@code loans}
     * @return the history of what was lent after each round's closes, with nothing lent before it
     */
    private static OperationHistory<DataSource> lendsAfterConcurrentCloses(
            Pool kind, int rounds, Function<SequentialSpec.Lent, Object> result) throws Throwable {
        String url = "jdbc:h2:mem:loans" + DATABASES.incrementAndGet() + ";DB_CLOSE_DELAY=-1";
        DataSource pool = ConnectionPoolLibraryDefectTest.pool(kind, url, BORROWERS);
        OperationHistory<DataSource> history = OperationHistory.of(() -> pool);
        Map<Integer, Connection> handles = new ConcurrentHashMap<>();
        Map<Integer, Object> sessions = new ConcurrentHashMap<>();
        AtomicInteger bodies = new AtomicInteger();
        Throwable failure = null;
        try {
            LibraryDefectRuns.run(config(BORROWERS, rounds).build(), () -> {
                Connection handle = handles.computeIfAbsent(bodies.getAndIncrement() / BORROWERS, r -> connection(pool));
                LibraryDefectRuns.meet(); // every worker of the round has the handle
                closeQuietly(handle);
                LibraryDefectRuns.meet(); // every close has returned
                Connection[] mine = new Connection[1];
                SequentialSpec.Lent[] lent = new SequentialSpec.Lent[1];
                history.call("borrow", null, () -> {
                    try {
                        mine[0] = pool.getConnection();
                        lent[0] = new SequentialSpec.Lent(sessions.computeIfAbsent(
                                ConnectionPoolLibraryDefectTest.session(mine[0]), id -> "session " + id), true);
                    } catch (SQLException closedOrNone) {
                        lent[0] = new SequentialSpec.Lent(mine[0], false); // no item when the borrow itself failed
                    }
                    return result.apply(lent[0]);
                });
                LibraryDefectRuns.meet(); // all hold their connection at once
                if (lent[0].item() != null) {
                    history.run("giveBack", lent[0].item(), () -> closeQuietly(mine[0]));
                }
                LibraryDefectRuns.meet(); // nothing is lent when the next round starts
            });
        } catch (Throwable t) {
            failure = t;
        }
        ConnectionPoolLibraryDefectTest.close(pool, url, failure);
        return history;
    }

    private static Connection connection(DataSource pool) {
        try {
            return pool.getConnection();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void closeQuietly(Connection c) {
        try {
            c.close();
        } catch (SQLException alreadyClosed) {
            // a close that loses to another one may say so
        }
    }

    /**
     * Agroal lends a session that is already closed, 28 to 131 times in 150 rounds, and in 20 such runs
     * never lent one session twice, so the rule that catches it is the one about clean items. Up to three
     * runs, since the closes overlap by chance.
     */
    @Test
    void theCleanLoansRuleCatchesAgroalLendingAClosedConnection() throws Throwable {
        AssertionError reported = null;
        for (int run = 0; run < 3 && reported == null; run++) {
            OperationHistory<DataSource> history = lendsAfterConcurrentCloses(Pool.AGROAL, 150, lent -> lent);
            try {
                history.assertLinearizable(SequentialSpec.cleanLoans(BORROWERS));
            } catch (AssertionError e) {
                reported = e;
            }
        }
        assertNotNull(reported, "three runs of concurrent closes never had Agroal lend a closed connection");
        assertTrue(reported.getMessage().contains("is not linearizable"), reported.getMessage());
    }

    /**
     * HikariCP takes the same closes and marks a connection in use with one compare-and-set. All six are
     * out at once in every round, so the same history must break a limit of five: the rule did look.
     */
    @Test
    void theLoansRulePassesHikariAtItsSizeAndNotBelowIt() throws Throwable {
        OperationHistory<DataSource> history =
                lendsAfterConcurrentCloses(Pool.HIKARI, 30, SequentialSpec.Lent::item);
        history.assertLinearizable(SequentialSpec.loans(BORROWERS));
        assertThrows(AssertionError.class, () -> history.assertLinearizable(SequentialSpec.loans(BORROWERS - 1)));
    }
}
