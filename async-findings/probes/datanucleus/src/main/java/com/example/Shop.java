package com.example;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.Persistence;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A DataNucleus persistence unit over in-memory H2, or over an embedded PostgreSQL (Windows binaries)
 * with -Dprobe.postgres=true.
 */
public class Shop {
    public final EntityManagerFactory factory;
    private final String url, user;

    public Shop(String name, boolean level2, boolean commitOnly) throws Exception {
        boolean postgres = Boolean.getBoolean("probe.postgres");
        url = postgres ? EmbeddedPostgres.start().getJdbcUrl("postgres", "postgres") : "jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000";
        user = postgres ? "postgres" : "sa";
        Map<String, Object> settings = new HashMap<>();
        settings.put("jakarta.persistence.jdbc.driver", postgres ? "org.postgresql.Driver" : "org.h2.Driver");
        settings.put("jakarta.persistence.jdbc.url", url);
        settings.put("jakarta.persistence.jdbc.user", user);
        settings.put("jakarta.persistence.jdbc.password", "");
        settings.put("datanucleus.schema.autoCreateAll", "true");
        settings.put("datanucleus.connectionPoolingType", "dbcp2-builtin");
        settings.put("datanucleus.connectionPool.maxPoolSize", "30");
        if (!level2) settings.put("datanucleus.cache.level2.type", "none");
        if (commitOnly) settings.put("datanucleus.cache.level2.updateMode", "commit-only");
        factory = Persistence.createEntityManagerFactory("shop", settings);
    }

    public <T extends Balance> long create(Class<T> type) throws Exception {
        EntityManager em = factory.createEntityManager();
        try {
            T account = type.getDeclaredConstructor().newInstance();
            em.getTransaction().begin();
            em.persist(account);
            em.getTransaction().commit();
            return account.getId();
        } finally {
            em.close();
        }
    }

    /** The balance a new entity manager sees through find. */
    public int find(Class<? extends Balance> type, long id) {
        EntityManager em = factory.createEntityManager();
        try {
            return em.find(type, id).getBalance();
        } finally {
            em.close();
        }
    }

    /** Adds one in its own transaction; false if the commit was refused. */
    public boolean increment(Class<? extends Balance> type, long id) {
        EntityManager em = factory.createEntityManager();
        try {
            em.getTransaction().begin();
            Balance account = em.find(type, id);
            // Every commit adds one to both, so a versioned account must always read as version = balance + 1.
            if (account instanceof Account versioned && versioned.getVersion() != versioned.getBalance() + 1) {
                lastInconsistent = "balance=" + versioned.getBalance() + ",version=" + versioned.getVersion();
                inconsistent.incrementAndGet();
            }
            account.setBalance(account.getBalance() + 1);
            em.getTransaction().commit();
            return true;
        } catch (RuntimeException refused) {
            lastRefusal = refused.getClass().getSimpleName() + " " + (refused.getCause() == null ? "" : refused.getCause().getClass().getSimpleName());
            if (em.getTransaction().isActive()) em.getTransaction().rollback();
            return false;
        } finally {
            em.close();
        }
    }

    public volatile String lastRefusal = "none", lastInconsistent = "none";
    public final AtomicInteger inconsistent = new AtomicInteger();

    private static String table(Class<?> type) {
        return "\"" + type.getSimpleName().toUpperCase() + "\"";
    }

    /** Sets the balance with plain JDBC, behind DataNucleus's back. */
    public void change(Class<?> type, long id, int balance) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, ""); Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE " + table(type) + " SET \"BALANCE\" = " + balance + " WHERE \"ID\" = " + id);
        }
    }

    /** The balance in the database row, read with plain JDBC. */
    public int row(Class<?> type, long id) throws Exception {
        try (Connection c = DriverManager.getConnection(url, user, ""); Statement s = c.createStatement();
                ResultSet r = s.executeQuery("SELECT \"BALANCE\" FROM " + table(type) + " WHERE \"ID\" = " + id)) {
            r.next();
            return r.getInt(1);
        }
    }
}
