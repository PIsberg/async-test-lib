package com.example.regressions.openjpa;

// caught-by #1897: INVARIANT

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.Persistence;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.openjpa.Runs.causeChain;
import static com.example.regressions.openjpa.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache OpenJPA 4.2.0 with its data cache and query cache on: a JPQL query returns a value older
 * than the caller's own commit, and keeps returning it after all writing has stopped
 * (async-findings report 60, #1897). The report measured it in 5 of 6100 unarranged trials and
 * left the cause open. Read in the 4.2.0 sources: {@code BrokerImpl.endStoreManagerTransaction}
 * evicts the changed types from the query cache and only then commits the JDBC connection, and with
 * the {@code sjvm} commit provider nothing evicts again after the commit. A query that misses the
 * cache inside that window reads the old row and caches it until the next write to the type. The
 * window is confirmed in the bytecode and this test widens it; that the report's unarranged
 * failures came from this window rather than another is inferred, not shown.
 *
 * <p>Two workers per round, one counter per round, ordered by rendezvous. The writer adds one to the
 * counter and commits; {@link CommitWindow}, a {@code JDBCListener}, holds its commit after the
 * eviction, as a slow commit would. The reader runs the query in that window and reads total 0,
 * which every run checks so neither test can pass without the overlap. Then the writer queries:
 * the invariant is that a query after a caller's commit returns at least what it committed, here 1.
 * The twin runs the same rounds with the query cache off and the data cache on (the report's
 * control), and every query after the commit returns 1.
 */
class StaleQueryAfterOwnCommitTest {

    private static final int ROUNDS = 5;
    private static final String QUERY = "select c.total from Counter c where c.id = :id";

    private static long query(EntityManagerFactory factory, long id) {
        try (EntityManager em = factory.createEntityManager()) {
            return em.createQuery(QUERY, Long.class).setParameter("id", id).getSingleResult();
        }
    }

    private static long row(EntityManagerFactory factory, long id) {
        try (EntityManager em = factory.createEntityManager()) {
            return ((Number) em.createNativeQuery("select total from Counter where id = " + id).getSingleResult()).longValue();
        }
    }

    private static EntityManagerFactory open(boolean queryCache, String database) {
        return Persistence.createEntityManagerFactory("regression", Map.of(
                "jakarta.persistence.jdbc.url", "jdbc:h2:mem:" + database + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
                "openjpa.QueryCache", String.valueOf(queryCache)));
    }

    /** Runs the rounds on a factory {@link #open} built; the caller closes it. */
    private static void run(EntityManagerFactory factory) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger checked = new AtomicInteger();
        Set<Long> created = ConcurrentHashMap.newKeySet();
        AsyncTestRunner.run(config(2, ROUNDS).timeoutMs(60_000).build(), () -> {
            int body = bodies.getAndIncrement();
            boolean writer = body % 2 == 0;
            long id = body / 2 + 1;
            if (writer) {
                try (EntityManager em = factory.createEntityManager()) {
                    em.getTransaction().begin();
                    em.persist(new Counter(id));
                    em.getTransaction().commit();
                }
                created.add(id);
            }
            AsyncTestContext.rendezvous(); // the counter exists with total 0
            if (writer) {
                try (EntityManager em = factory.createEntityManager()) {
                    em.getTransaction().begin();
                    em.find(Counter.class, id).add();
                    CommitWindow.armForThisThread();
                    em.getTransaction().commit(); // waits in CommitWindow for the reader's query
                }
            } else {
                AsyncTestContext.rendezvous(); // the writer is inside its commit window
                long inWindow = query(factory, id);
                AsyncTestContext.rendezvous(); // the query has returned
                if (inWindow != 0) {
                    throw new AssertionError("the reader's query did not run before the commit in round " + id
                            + ": it returned " + inWindow);
                }
            }
            AsyncTestContext.rendezvous(); // the writer's commit of total 1 is done
            if (writer) {
                long afterOwnCommit = query(factory, id);
                if (afterOwnCommit < 1) {
                    long again = query(factory, id);
                    throw new AssertionError("a query after this worker's own commit of total 1 returned "
                            + afterOwnCommit + " in round " + id + "; with no writer left it still returns " + again
                            + " while the row holds " + row(factory, id));
                }
                checked.incrementAndGet();
            }
        });
        assertEquals(ROUNDS, created.size(), "rounds that created their counter");
        assertEquals(ROUNDS, checked.get(), "rounds whose writer read its own commit back");
    }

    @Test
    void withTheQueryCacheOnAQueryReturnsAValueOlderThanTheCallersOwnCommit() {
        EntityManagerFactory factory = open(true, "query-cache-on");
        Throwable thrown;
        try {
            thrown = assertThrows(Throwable.class, () -> run(factory));
        } finally {
            factory.close();
        }
        String chain = causeChain(thrown);
        assertTrue(chain.contains("a query after this worker's own commit of total 1 returned 0"), chain);
        assertTrue(chain.contains("with no writer left it still returns 0 while the row holds 1"), chain);
    }

    @Test
    void withTheQueryCacheOffEveryQueryAfterTheCommitSeesIt() throws Throwable {
        EntityManagerFactory factory = open(false, "query-cache-off");
        try {
            run(factory);
        } finally {
            factory.close();
        }
    }
}
