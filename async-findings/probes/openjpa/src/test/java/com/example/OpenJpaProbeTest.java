package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.LockModeType;
import com.example.model.Counter;
import com.example.model.Item;
import jakarta.persistence.Persistence;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * OpenJPA over H2 with its data cache and query cache on. Every body adds one to one of four
 * versioned counters, retrying when the version check refuses it, persists five items with generated
 * ids, and reads the counter again through a new entity manager, by find and by query: neither read
 * may be older than what this body just committed.
 */
class OpenJpaProbeTest {
    static EntityManagerFactory factory;
    static final AtomicInteger bodies = new AtomicInteger(), refused = new AtomicInteger(), stale = new AtomicInteger(),
            persisted = new AtomicInteger(), staleQuery = new AtomicInteger();
    static final AtomicLong increments = new AtomicLong();
    static final Map<Long, Integer> ids = new ConcurrentHashMap<>();
    static final Map<String, Integer> failures = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() {
        factory = Persistence.createEntityManagerFactory("probe");
        try (EntityManager em = factory.createEntityManager()) {
            em.getTransaction().begin();
            for (long i = 1; i <= 4; i++) em.persist(new Counter(i));
            em.getTransaction().commit();
        }
    }

    @AsyncTest(threads = 8, invocations = 50, detectAll = true, timeoutMs = 180000)
    void incrementPersistAndReadBack() {
        int n = bodies.incrementAndGet();
        long key = n % 4 + 1;
        try {
            long committed = -1;
            while (committed < 0) {
                try (EntityManager em = factory.createEntityManager()) {
                    em.getTransaction().begin();
                    try {
                        Counter c = em.find(Counter.class, key, n % 2 == 0 ? LockModeType.OPTIMISTIC_FORCE_INCREMENT : LockModeType.NONE);
                        c.add();
                        em.getTransaction().commit();
                        committed = c.getTotal();
                        increments.incrementAndGet();
                    } catch (Exception e) {
                        if (em.getTransaction().isActive()) em.getTransaction().rollback();
                        if (!(e instanceof jakarta.persistence.OptimisticLockException || e.getCause() instanceof jakarta.persistence.OptimisticLockException)) {
                            throw e;
                        }
                        refused.incrementAndGet();
                    }
                }
            }
            try (EntityManager em = factory.createEntityManager()) {
                if (em.find(Counter.class, key).getTotal() < committed) stale.incrementAndGet();
            }
            try (EntityManager em = factory.createEntityManager()) {
                long queried = em.createQuery("select c.total from Counter c where c.id = :id", Long.class).setParameter("id", key).getSingleResult();
                if (queried < committed) staleQuery.incrementAndGet();
            }
            try (EntityManager em = factory.createEntityManager()) {
                em.getTransaction().begin();
                Item[] items = new Item[5];
                for (int i = 0; i < 5; i++) em.persist(items[i] = new Item(n));
                em.getTransaction().commit();
                for (Item item : items) {
                    persisted.incrementAndGet();
                    ids.merge(item.getId(), 1, Integer::sum);
                }
            }
        } catch (Exception e) {
            String m = String.valueOf(e.getMessage()).lines().limit(3).reduce("", (a, b) -> a + " " + b.trim()).replaceAll("\\d+", "N");
            failures.merge(e.getClass().getSimpleName() + ":" + m.substring(0, Math.min(300, m.length())), 1, Integer::sum);
        }
    }

    @AfterAll
    static void verify() {
        long db, cached = 0, rows;
        try (EntityManager em = factory.createEntityManager()) {
            db = ((Number) em.createNativeQuery("select sum(total) from Counter").getSingleResult()).longValue();
            rows = ((Number) em.createNativeQuery("select count(*) from Item").getSingleResult()).longValue();
            for (long i = 1; i <= 4; i++) cached += em.find(Counter.class, i).getTotal();
        }
        factory.close();
        System.out.println("PROBE openjpa bodies=" + bodies + " increments=" + increments + " database=" + db + " throughCache=" + cached
                + " versionRefusals=" + refused + " staleFindAfterOwnCommit=" + stale + " staleQueryAfterOwnCommit=" + staleQuery + " itemsPersisted=" + persisted
                + " distinctIds=" + ids.size() + " itemRows=" + rows + " failures=" + failures);
        assertEquals(increments.get(), db, "increments lost in the database");
        assertEquals(db, cached, "shared cache differs from the database");
        assertEquals(0, stale.get() + staleQuery.get(), "read older than own commit");
        assertEquals(persisted.get(), ids.size(), "an id was handed out twice");
    }
}
