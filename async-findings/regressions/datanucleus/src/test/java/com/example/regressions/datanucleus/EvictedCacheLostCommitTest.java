package com.example.regressions.datanucleus;

// caught-by #1906: INVARIANT

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import jakarta.persistence.Cache;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.Persistence;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import javax.sql.DataSource;
import java.io.File;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.datanucleus.Runs.causeChain;
import static com.example.regressions.datanucleus.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DataNucleus 6.0.11 (JPA, datanucleus-api-jakarta 6.0.1) on PostgreSQL: with
 * {@code Cache.evict} called beside writes, the second level cache hands a writer an entity whose
 * version is newer than its balance, the optimistic check passes, and the commit overwrites another
 * transaction's increment, so successful commits disappear despite {@code @Version} (async-findings
 * report 66, #1906, not reported upstream). {@code StateManagerImpl.updateLevel2CacheForFields}
 * copies the cached entry, overwrites some fields with what this object read, and puts the copy back
 * with no lock. The report measured 6 to 12 lost commits per run on PostgreSQL, and 0 with the
 * second level cache off.
 *
 * <p>Eight workers per round on an account of their own: five add one to the balance 40 times
 * each, every attempt in a new entity manager and transaction, two only {@code find} the account,
 * and the eighth evicts it from the second level cache, all until the five are done. The readers
 * raise the share of rounds that lose a commit: 33 of 100 with them against 14 of 100 without, in
 * one measured run each. The invariant is that the row holds every increment whose
 * {@code commit()} returned. The twin is the same workload with the second level cache switched
 * off ({@code datanucleus.cache.level2.type=none}), the configuration the report found free of the
 * loss; it must commit at least one increment per round and lose none.
 *
 * <p>PostgreSQL runs from the zonky binaries on the test classpath (no Docker, no download), with
 * its files under {@code target/}.
 */
class EvictedCacheLostCommitTest {

    private static final int THREADS = 8;
    private static final int READERS = 2;
    private static final int WRITERS = THREADS - 1 - READERS;
    private static final int ATTEMPTS = 40;
    /**
     * With this setup 33 of 100 rounds lost a commit in one measured run (Windows, 16 cores, shared
     * with other builds), and 4-core Linux runs failed within 0.4 s; 200 leaves room for a far lower
     * rate. The twin runs all 200 in about 15 to 25 s.
     */
    private static final int ROUNDS = 200;

    private static EmbeddedPostgres postgres;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder()
                .setOverrideWorkingDirectory(new File("target/embedded-pg"))
                .setDataDirectory(new File("target/embedded-pg-data"))
                .setCleanDataDirectory(true)
                .start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (postgres != null) {
            postgres.close();
        }
    }

    private static EntityManagerFactory open(boolean level2) {
        Map<String, Object> settings = new HashMap<>();
        settings.put("jakarta.persistence.jdbc.driver", "org.postgresql.Driver");
        settings.put("jakarta.persistence.jdbc.url", postgres.getJdbcUrl("postgres", "postgres"));
        settings.put("jakarta.persistence.jdbc.user", "postgres");
        settings.put("jakarta.persistence.jdbc.password", "");
        settings.put("datanucleus.schema.autoCreateAll", "true");
        settings.put("datanucleus.connectionPoolingType", "dbcp2-builtin");
        settings.put("datanucleus.connectionPool.maxPoolSize", "30");
        if (!level2) {
            settings.put("datanucleus.cache.level2.type", "none");
        }
        return Persistence.createEntityManagerFactory("bank", settings);
    }

    private static long create(EntityManagerFactory factory) {
        EntityManager em = factory.createEntityManager();
        try {
            Account account = new Account();
            em.getTransaction().begin();
            em.persist(account);
            em.getTransaction().commit();
            return account.getId();
        } finally {
            em.close();
        }
    }

    /** Adds one in its own transaction; false if the commit was refused. */
    private static boolean increment(EntityManagerFactory factory, long id) {
        EntityManager em = factory.createEntityManager();
        try {
            em.getTransaction().begin();
            Account account = em.find(Account.class, id);
            account.setBalance(account.getBalance() + 1);
            em.getTransaction().commit();
            return true;
        } catch (jakarta.persistence.PersistenceException refused) {
            if (em.getTransaction().isActive()) {
                em.getTransaction().rollback();
            }
            if (!optimisticLockFailure(refused)) {
                throw refused; // a connection or pool error is not a refused increment
            }
            return false;
        } finally {
            em.close();
        }
    }

    /** Whether {@code e} is the documented {@code @Version} conflict, anywhere in its cause chain. */
    private static boolean optimisticLockFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof jakarta.persistence.OptimisticLockException
                    || t instanceof org.datanucleus.exceptions.NucleusOptimisticException) {
                return true;
            }
        }
        return false;
    }

    /** The balance in the row, read with plain JDBC, past every DataNucleus cache. */
    private static int row(DataSource database, long id) throws Exception {
        try (Connection c = database.getConnection(); Statement s = c.createStatement();
                ResultSet r = s.executeQuery("SELECT \"BALANCE\" FROM \"ACCOUNT\" WHERE \"ID\" = " + id)) {
            r.next();
            return r.getInt(1);
        }
    }

    private static void run(boolean level2) throws Throwable {
        EntityManagerFactory factory = open(level2);
        DataSource database = postgres.getPostgresDatabase();
        AtomicInteger bodies = new AtomicInteger();
        Map<Integer, Long> accounts = new ConcurrentHashMap<>();
        Map<Integer, AtomicInteger> committed = new ConcurrentHashMap<>();
        Map<Integer, AtomicInteger> writersDone = new ConcurrentHashMap<>();
        try {
            AsyncTestRunner.run(config(THREADS, ROUNDS).build(), () -> {
                int body = bodies.getAndIncrement();
                int round = body / THREADS;
                int role = body % THREADS;
                boolean evictor = role == 0;
                long id = accounts.computeIfAbsent(round, r -> create(factory));
                AtomicInteger commits = committed.computeIfAbsent(round, r -> new AtomicInteger());
                AtomicInteger done = writersDone.computeIfAbsent(round, r -> new AtomicInteger());
                AsyncTestContext.rendezvous(); // the account exists
                if (evictor) {
                    Cache cache = factory.getCache(); // null with the second level cache off: nothing to evict
                    while (done.get() < WRITERS) {
                        if (cache != null) {
                            cache.evict(Account.class, id);
                        }
                        Thread.onSpinWait();
                    }
                } else if (role <= READERS) {
                    while (done.get() < WRITERS) {
                        EntityManager em = factory.createEntityManager();
                        try {
                            em.find(Account.class, id);
                        } finally {
                            em.close();
                        }
                    }
                } else {
                    for (int i = 0; i < ATTEMPTS; i++) {
                        if (increment(factory, id)) {
                            commits.incrementAndGet();
                        }
                    }
                    done.incrementAndGet();
                }
                AsyncTestContext.rendezvous(); // every writer has finished
                if (evictor) {
                    int inRow = row(database, id);
                    if (inRow < commits.get()) {
                        throw new AssertionError((commits.get() - inRow) + " committed increments missing from account "
                                + id + " in round " + round + ": " + commits.get() + " commits returned, row holds " + inRow);
                    }
                    if (inRow > commits.get()) {
                        throw new AssertionError("account " + id + " in round " + round + " holds " + inRow
                                + " increments, more than the " + commits.get() + " commits that returned");
                    }
                    if (inRow == 0) {
                        throw new AssertionError("no increment of account " + id + " committed in round " + round);
                    }
                }
            });
        } finally {
            factory.close();
        }
    }

    @Test
    void evictingTheSecondLevelCacheBesideWritesLosesCommittedIncrements() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(true));
        assertTrue(causeChain(thrown).contains("committed increments missing from account"), causeChain(thrown));
    }

    @Test
    void withTheSecondLevelCacheOffEveryCommittedIncrementIsInTheRow() throws Throwable {
        run(false);
    }
}
