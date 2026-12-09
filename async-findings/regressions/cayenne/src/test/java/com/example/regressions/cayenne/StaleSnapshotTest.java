package com.example.regressions.cayenne;

// caught-by #1905: INVARIANT

import org.apache.cayenne.Cayenne;
import org.apache.cayenne.ObjectContext;
import org.apache.cayenne.access.DbGenerator;
import org.apache.cayenne.access.OptimisticLockException;
import org.apache.cayenne.configuration.server.ServerRuntime;
import org.apache.cayenne.log.JdbcEventLogger;
import org.h2.jdbcx.JdbcConnectionPool;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.cayenne.Runs.causeChain;
import static com.example.regressions.cayenne.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache Cayenne 4.2.3: after a lookup by primary key overlaps a commit, the shared snapshot cache
 * keeps the old row, so every new context sees the old balance; with optimistic locking the row
 * can then no longer be written, since every update is checked against that old balance and fails
 * with {@code OptimisticLockException} (async-findings report 65, #1905; the report saw 200 of 200
 * accounts stale with one writer and one reader). {@code DataRowStore} takes no lock around its
 * updates: a fetched row is stored after a separate "is it cached?" check, and a commit whose
 * version does not match the cached one removes the entry. Fixed in 5.0-RC1 by CAY-3047.
 *
 * <p>Each round has an account of its own, balance 0, and two workers: one makes 20 increments,
 * each in a new context ({@code Cayenne.objectForPK}, {@code commitChanges}), while the other looks
 * the account up by primary key in new contexts until the writer stops. Then a lookup in a new
 * context must return the balance the row holds over JDBC. On a mismatch the round tries 20 more
 * increments to show what an application sees. The runner stops at the first failing round, so
 * the 50-round cap costs time only when the defect does not show. The twin runs the same workload
 * with the shared cache off ({@code cayenne.DataDomain.sharedCache=false}, the workaround the report
 * confirmed) and asserts in every round that all 20 increments committed and the row holds 20.
 */
class StaleSnapshotTest {

    private static final int INCREMENTS = 20;

    /** A Cayenne runtime over its own in-memory H2 database. */
    private record Shop(JdbcConnectionPool pool, ServerRuntime runtime) {

        static Shop open(String project) {
            JdbcConnectionPool pool = JdbcConnectionPool.create("jdbc:h2:mem:" + project + System.nanoTime()
                    + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000", "sa", "");
            pool.setMaxConnections(30);
            ServerRuntime runtime = ServerRuntime.builder().addConfig(project + ".xml").dataSource(pool).build();
            try {
                new DbGenerator(runtime.getDataDomain().getDefaultNode().getAdapter(),
                        runtime.getDataDomain().getDataMaps().iterator().next(),
                        runtime.getInjector().getInstance(JdbcEventLogger.class)).runGenerator(pool);
            } catch (Exception e) {
                throw new IllegalStateException("could not create the ACCOUNT table", e);
            }
            return new Shop(pool, runtime);
        }

        long create() {
            ObjectContext context = runtime.newContext();
            Account account = context.newObject(Account.class);
            account.writeProperty("balance", 0);
            context.commitChanges();
            return Cayenne.longPKForObject(account);
        }

        /** The balance a new context sees for the account, looked up by primary key. */
        int find(long id) {
            return ((Account) Cayenne.objectForPK(runtime.newContext(), "Account", id)).balance();
        }

        /** Adds one in a new context; false when the commit fails its optimistic lock check. */
        boolean increment(long id) {
            ObjectContext context = runtime.newContext();
            Account account = (Account) Cayenne.objectForPK(context, "Account", id);
            account.writeProperty("balance", account.balance() + 1);
            try {
                context.commitChanges();
                return true;
            } catch (OptimisticLockException refused) {
                context.rollbackChanges();
                return false;
            }
        }

        /** The balance in the row, read over JDBC. */
        int row(long id) throws SQLException {
            try (Connection c = pool.getConnection(); Statement s = c.createStatement();
                    ResultSet r = s.executeQuery("SELECT BALANCE FROM ACCOUNT WHERE ID = " + id)) {
                r.next();
                return r.getInt(1);
            }
        }

        void close() {
            runtime.shutdown();
            pool.dispose();
        }
    }

    /** One round's account, the reader's stop flag and the writer's committed increments. */
    private record Round(long id, AtomicBoolean stop, AtomicInteger commits) {
    }

    private static void run(String project) throws Throwable {
        Shop shop = Shop.open(project);
        try {
            AtomicInteger bodies = new AtomicInteger();
            Map<Integer, Round> rounds = new ConcurrentHashMap<>();
            AsyncTestRunner.run(config(2, 50).build(), () -> {
                int body = bodies.getAndIncrement();
                boolean writer = body % 2 == 0;
                Round round = rounds.computeIfAbsent(body / 2,
                        n -> new Round(shop.create(), new AtomicBoolean(), new AtomicInteger()));
                AsyncTestContext.rendezvous();
                if (writer) {
                    try {
                        for (int i = 0; i < INCREMENTS; i++) {
                            if (shop.increment(round.id())) {
                                round.commits().incrementAndGet();
                            }
                        }
                    } finally {
                        round.stop().set(true);
                    }
                } else {
                    while (!round.stop().get()) {
                        shop.find(round.id());
                    }
                }
                AsyncTestContext.rendezvous(); // both have stopped
                if (writer) {
                    int row = shop.row(round.id());
                    int lookup = shop.find(round.id());
                    if (lookup != row) {
                        int refused = 0;
                        for (int i = 0; i < INCREMENTS; i++) {
                            if (!shop.increment(round.id())) {
                                refused++;
                            }
                        }
                        throw new AssertionError("account " + round.id() + ": a lookup by primary key returns balance "
                                + lookup + " while its row holds " + row + ", and " + refused + " of " + INCREMENTS
                                + " further increments failed with OptimisticLockException");
                    }
                    if (round.commits().get() != INCREMENTS || row != INCREMENTS) {
                        throw new AssertionError("account " + round.id() + ": " + round.commits() + " of " + INCREMENTS
                                + " increments committed and the row holds " + row);
                    }
                }
            });
        } finally {
            shop.close();
        }
    }

    @Test
    void aLookupOverlappingACommitLeavesAnOldRowCachedThatCanNoLongerBeWritten() {
        Throwable thrown = assertThrows(Throwable.class, () -> run("cayenne-shared"));
        assertTrue(causeChain(thrown).contains("and 20 of 20 further increments failed with OptimisticLockException"),
                causeChain(thrown));
    }

    @Test
    void withTheSharedCacheOffEveryIncrementCommitsAndEveryLookupSeesTheRow() throws Throwable {
        run("cayenne-unshared");
    }
}
