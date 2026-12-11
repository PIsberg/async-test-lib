package com.example.regressions.calcite;

// caught-by #2020: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.apache.calcite.adapter.java.ReflectiveSchema;
import org.apache.calcite.avatica.NoSuchStatementException;
import org.apache.calcite.jdbc.CalciteConnection;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.calcite.Runs.causeChain;
import static com.example.regressions.calcite.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache Calcite 1.42.0 with Avatica 1.28.0, the embedded {@code jdbc:calcite:} driver: statements
 * created on one shared connection collide (async-findings report 144, #2020). Avatica's
 * {@code MetaImpl.createStatement} takes the statement id from {@code connection.statementCount++}
 * on a plain {@code int}, so two threads can get the same id, and
 * {@code CalciteServerImpl.statementMap} is a plain {@code HashMap} that every create and close
 * writes. The caller sees an {@code AssertionError} from {@code addStatement} (two statements with
 * one id) or a {@code NoSuchStatementException} (another statement's close removed the entry). The
 * report saw 35 to 59 of 4,800 queries throw, never a wrong result, and needed both patches to
 * reach 4,800 of 4,800.
 *
 * <p>The schema is in memory, a {@code ReflectiveSchema} over a 1,000-row array, as in the report;
 * no server and no network. Eight workers per round each create a statement on the one connection,
 * run a count over it and close it, and every query must return its count. The test allows up to
 * 1,000 rounds and the runner stops at the first failing one; the report's rate fails a round about
 * one time in eight. The twin is the usual JDBC rule: the same queries, each worker on a connection
 * no other worker uses at the same time, and all 800 counts must come back right.
 */
public class SharedConnectionStatementsTest {

    private static final int THREADS = 8;
    private static final int ROWS = 1_000;
    private static final int DEPTS = 10;

    /** One employee row; public, since the code Calcite generates reads the fields directly. */
    public static class Emp {
        public final int id;
        public final int dept;

        public Emp(int id, int dept) {
            this.id = id;
            this.dept = dept;
        }
    }

    /** The schema object: one table, {@code emps}. */
    public static class Hr {
        public final Emp[] emps = new Emp[ROWS];

        public Hr() {
            for (int i = 0; i < ROWS; i++) {
                emps[i] = new Emp(i, i % DEPTS);
            }
        }
    }

    private static Connection open(Hr hr) throws SQLException {
        Properties p = new Properties();
        p.setProperty("lex", "JAVA");
        Connection c = DriverManager.getConnection("jdbc:calcite:", p);
        c.unwrap(CalciteConnection.class).getRootSchema().add("hr", new ReflectiveSchema(hr));
        return c;
    }

    /** Names the collision when the failure is one, or returns null. */
    private static String collision(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof NoSuchStatementException) {
                return "a statement's entry was gone (NoSuchStatementException)";
            }
            StackTraceElement[] at = t.getStackTrace();
            if (t instanceof AssertionError && at.length > 0 && "addStatement".equals(at[0].getMethodName())) {
                return "two statements got one id (AssertionError from addStatement)";
            }
        }
        return null;
    }

    private static void run(boolean shared, int rounds) throws Throwable {
        Hr hr = new Hr();
        List<Connection> connections = new ArrayList<>();
        for (int i = 0; i < (shared ? 1 : THREADS); i++) {
            connections.add(open(hr));
        }
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger right = new AtomicInteger();
        try {
            Usefulness.run(config(THREADS, rounds).build(), () -> {
                int body = bodies.getAndIncrement();
                Connection c = connections.get(shared ? 0 : body % THREADS);
                int dept = body % DEPTS;
                Usefulness.meet();
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery("select count(*) from hr.emps where dept = " + dept)) {
                    rs.next();
                    assertEquals(ROWS / DEPTS, rs.getLong(1), "count of dept " + dept);
                } catch (Throwable failure) {
                    String kind = collision(failure);
                    if (kind == null) {
                        throw failure;
                    }
                    throw new AssertionError("statement collision on the shared connection in round "
                            + body / THREADS + ": " + kind, failure);
                }
                right.incrementAndGet();
            });
        } finally {
            System.out.println("calcite " + (shared ? "shared connection" : "connection per worker") + ": "
                    + right + " of " + bodies + " queries right");
            for (Connection c : connections) {
                c.close();
            }
        }
        assertEquals(THREADS * rounds, right.get(), "queries that returned their count");
    }

    @Test
    @Tag("async-finding-2020")
    void statementsCreatedOnOneSharedConnectionCollide() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(true, 1_000));
        String chain = causeChain(thrown);
        System.out.println("calcite shared connection failed with: " + chain.lines().findFirst().orElse(""));
        assertTrue(chain.contains("statement collision on the shared connection"), chain);
    }

    @Test
    void aConnectionPerWorkerAnswersEveryQuery() throws Throwable {
        run(false, 100);
    }
}
