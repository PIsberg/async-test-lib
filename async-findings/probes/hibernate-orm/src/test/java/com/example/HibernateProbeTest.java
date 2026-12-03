package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.hibernate.SessionFactory;
import org.hibernate.StaleObjectStateException;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * A shared SessionFactory with a pooled sequence: ids are never handed out twice, a session reads
 * its own rows through cold query plans, and with @Version no committed increment of a hot row is
 * lost.
 */
class HibernateProbeTest {
    static final int HOT = 3;
    static SessionFactory factory;
    static final long[] hot = new long[HOT];

    @BeforeAll
    static void start() {
        factory = new Configuration()
                .addAnnotatedClass(Account.class)
                .setProperty("jakarta.persistence.jdbc.url", "jdbc:h2:mem:orm;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000")
                .setProperty("jakarta.persistence.jdbc.user", "sa")
                .setProperty("jakarta.persistence.jdbc.password", "")
                .setProperty("hibernate.connection.pool_size", "20")
                .setProperty("hibernate.hbm2ddl.auto", "create")
                .buildSessionFactory();
        factory.inTransaction(s -> {
            for (int i = 0; i < HOT; i++) {
                Account a = new Account("hot-" + i);
                s.persist(a);
                s.flush();
                hot[i] = a.id;
            }
        });
    }

    @AfterAll
    static void stop() {
        factory.close();
    }

    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger duplicates = new AtomicInteger();
    final AtomicInteger commits = new AtomicInteger();
    final AtomicInteger conflicts = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();
    final Set<Long> ids = ConcurrentHashMap.newKeySet();

    @AfterEach
    void check() {
        long total = factory.fromTransaction(s -> s.createSelectionQuery("select sum(a.balance) from Account a", Long.class).getSingleResult());
        System.out.println("PROBE bodies=" + bodies + " ids=" + ids.size() + " duplicateIds=" + duplicates + " wrong=" + wrong
                + " commits=" + commits + " conflicts=" + conflicts + " sumOfBalances=" + total + " errors=" + errors);
        assertEquals(0, errors.get(), "a Hibernate call threw");
        assertEquals(0, duplicates.get(), "an id was generated twice");
        assertEquals(0, wrong.get(), "a session read something other than its own row");
        assertEquals(commits.get(), total, "a committed increment was lost, or counted twice");
    }

    @AsyncTest(threads = 6, invocations = 30, detectAll = true, timeoutMs = 600_000)
    void body() {
        int n = bodies.incrementAndGet();
        String owner = "user-" + n;
        try {
            Long id = factory.fromTransaction(s -> {
                Account a = new Account(owner);
                s.persist(a);
                return a.id;
            });
            if (!ids.add(id)) duplicates.incrementAndGet();
            factory.inTransaction(s -> {
                Account found = s.find(Account.class, id);
                Account queried = s.createSelectionQuery("from Account a where a.owner = :o", Account.class).setParameter("o", owner).getSingleResult();
                if (found != queried || !owner.equals(found.owner)) wrong.incrementAndGet();
            });
            try {
                factory.inTransaction(s -> s.find(Account.class, hot[n % HOT]).balance++);
                commits.incrementAndGet();
            } catch (Exception e) {
                if (!isStale(e)) throw e;
                conflicts.incrementAndGet();
            }
        } catch (Throwable t) {
            if (errors.incrementAndGet() < 4) t.printStackTrace(System.out);
        }
    }

    static boolean isStale(Throwable t) {
        for (; t != null; t = t.getCause()) {
            if (t instanceof StaleObjectStateException || t instanceof jakarta.persistence.OptimisticLockException) return true;
        }
        return false;
    }
}
