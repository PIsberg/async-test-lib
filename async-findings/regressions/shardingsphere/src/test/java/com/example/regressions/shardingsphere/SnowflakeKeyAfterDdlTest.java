package com.example.regressions.shardingsphere;

// caught-by #2006: INVARIANT

import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.example.regressions.shardingsphere.Runs.causeChain;
import static com.example.regressions.shardingsphere.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache ShardingSphere JDBC 5.5.3: every single-table {@code CREATE TABLE} or {@code DROP TABLE}
 * rebuilds the database's rules, and with them a new {@code SnowflakeKeyGenerateAlgorithm} whose
 * {@code sequence}, {@code lastMillis} and {@code sequenceOffset} start over, while statements that
 * started on the old rules keep generating with the old instance (async-findings report 136,
 * #2006). Two instances with the same worker id then hand out the same key in the same
 * millisecond. With {@code order_id} as the primary key the second insert is rejected; without one
 * both rows would be stored. The report saw 282 and 286 rejections in 24,000 inserts next to one
 * DDL thread, and none without it. No overlap is needed: a key issued just before a rebuild can be
 * issued again by the new instance in the same millisecond, so serializing DDL against inserts does
 * not prevent it (1 duplicate in 2,000 inserts with a read-write lock, seen twice in about 30 runs
 * and once more while this build was integrated).
 *
 * <p>The invariant: every insert through the data source gets a key no other insert got. Each round
 * has 9 workers: 8 insert {@value #INSERTS} orders each through the generated {@code order_id}, and
 * one creates and drops a single table until they are done. A round fails when any insert was
 * rejected as a duplicate key. Other insert failures of the same rebuild window (the report's
 * statements sent unrewritten as {@code t_order}, 9 to 14 in 24,000, not root-caused) are counted
 * and printed but not asserted. The runner stops at the first failing round, so the 20-round cap
 * costs time only when the defect does not show.
 *
 * <p>The twin is the report's control: the same 8 inserters with no DDL, so the rules are never
 * rebuilt while they run. It must store every order with no failure of any kind. It runs first, in
 * a JVM no failed run has touched (see {@link ConcurrentDdlTest}).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SnowflakeKeyAfterDdlTest {

    private static final int INSERTERS = 8;
    static final int INSERTS = 250;

    /** One round's shared state: inserters still running, and what they saw. */
    private record Round(AtomicInteger running, AtomicInteger duplicates, AtomicInteger otherFailures,
                         AtomicReference<String> firstDuplicate, AtomicInteger ddl) {
        Round() {
            this(new AtomicInteger(INSERTERS), new AtomicInteger(), new AtomicInteger(), new AtomicReference<>(),
                    new AtomicInteger());
        }
    }

    private static void run(DataSource ds, boolean ddl, int rounds, AtomicInteger stored,
                            Map<String, AtomicInteger> failures) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        Map<Integer, Round> byRound = new ConcurrentHashMap<>();
        AsyncTestRunner.run(config(INSERTERS + 1, rounds).build(), () -> {
            int body = bodies.getAndIncrement();
            int n = body / (INSERTERS + 1);
            Round round = byRound.computeIfAbsent(n, k -> new Round());
            AsyncTestContext.rendezvous(); // every worker has the round's state
            if (body % (INSERTERS + 1) == 0) {
                for (int i = 0; ddl && round.running().get() > 0; i++) {
                    String table = "t_k_" + n + "_" + i;
                    ddl(ds, "CREATE TABLE " + table + " (id INT PRIMARY KEY)");
                    ddl(ds, "DROP TABLE " + table);
                    round.ddl().incrementAndGet();
                }
            } else {
                try {
                    for (int i = 0; i < INSERTS; i++) {
                        try {
                            Shards.insertOrder(ds, body);
                            stored.incrementAndGet();
                        } catch (SQLException e) {
                            String message = String.valueOf(e.getMessage());
                            if (message.contains("Unique index or primary key violation")) {
                                round.duplicates().incrementAndGet();
                                round.firstDuplicate().compareAndSet(null, message.split("\\R")[0]);
                            } else {
                                round.otherFailures().incrementAndGet();
                                failures.computeIfAbsent(message.split("\\R")[0].replaceAll("[0-9]{6,}", "N"),
                                        k -> new AtomicInteger()).incrementAndGet();
                            }
                        }
                    }
                } finally {
                    round.running().decrementAndGet();
                }
            }
            AsyncTestContext.rendezvous(); // the inserts and the DDL of this round are done
            if (body % (INSERTERS + 1) == 0) {
                if (round.duplicates().get() > 0) {
                    throw new AssertionError(round.duplicates() + " of " + INSERTERS * INSERTS
                            + " inserts were rejected as a duplicate generated order_id while "
                            + round.ddl() + " CREATE/DROP TABLE pairs ran (" + round.otherFailures()
                            + " other insert failures); first: " + round.firstDuplicate());
                }
                assertTrue(!ddl || round.ddl().get() > 0, "round " + n + " ran no DDL");
            }
        });
    }

    private static void ddl(DataSource ds, String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    @Test
    @Order(1)
    void withoutDdlEveryKeyIsUnique() throws Throwable {
        DataSource ds = Shards.open();
        try {
            AtomicInteger stored = new AtomicInteger();
            Map<String, AtomicInteger> failures = new ConcurrentHashMap<>();
            run(ds, false, 5, stored, failures);
            assertEquals(Map.of(), failures, "insert failures other than a duplicate key");
            assertEquals(5 * INSERTERS * INSERTS, stored.get(), "inserts accepted");
            assertEquals(5 * INSERTERS * INSERTS, Shards.countOrders(ds), "orders stored");
        } finally {
            Shards.close(ds);
        }
    }

    @Test
    @Order(2)
    void aRuleRebuildDuringInsertsHandsOutDuplicateKeys() throws Exception {
        Map<String, AtomicInteger> failures = new ConcurrentHashMap<>();
        DataSource ds = Shards.open();
        Throwable thrown;
        try {
            thrown = assertThrows(Throwable.class, () -> run(ds, true, 20, new AtomicInteger(), failures));
        } finally {
            Shards.close(ds);
        }
        String chain = causeChain(thrown);
        System.out.println("Insert failures other than a duplicate key: " + failures);
        assertTrue(chain.contains("rejected as a duplicate generated order_id"), chain);
        assertTrue(chain.contains("Unique index or primary key violation"), chain);
    }
}
