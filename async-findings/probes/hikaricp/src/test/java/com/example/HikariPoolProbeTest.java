package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** HikariCP pool of 4 over H2: no physical connection leased twice, never more than 4 leased, active count returns to 0. */
class HikariPoolProbeTest {
    HikariDataSource ds;
    final Set<Object> leased = ConcurrentHashMap.newKeySet();
    final AtomicInteger doubleLease = new AtomicInteger();
    final AtomicInteger maxLeased = new AtomicInteger();
    final AtomicInteger nowLeased = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrongAnswer = new AtomicInteger();

    @BeforeEach
    void setUp() {
        HikariConfig c = new HikariConfig();
        c.setJdbcUrl("jdbc:h2:mem:hk;DB_CLOSE_DELAY=-1");
        c.setMaximumPoolSize(4);
        c.setMinimumIdle(1);
        c.setIdleTimeout(10_000);
        c.setMaxLifetime(30_000);
        c.setConnectionTimeout(20_000);
        ds = new HikariDataSource(c);
    }

    @AfterEach
    void check() {
        int active = ds.getHikariPoolMXBean().getActiveConnections();
        int total = ds.getHikariPoolMXBean().getTotalConnections();
        System.out.println("PROBE bodies=" + bodies + " doubleLease=" + doubleLease + " maxLeased=" + maxLeased + " errors=" + errors
                + " wrong=" + wrongAnswer + " active=" + active + " total=" + total);
        ds.close();
        assertEquals(0, doubleLease.get(), "a physical connection was leased to two threads at once");
        assertTrue(maxLeased.get() <= 4, "more than 4 leased: " + maxLeased);
        assertEquals(0, errors.get(), "borrow or query threw");
        assertEquals(0, wrongAnswer.get(), "query returned a wrong answer");
        assertEquals(0, active, "active connections after all returned");
        assertTrue(total <= 4, "total connections " + total);
    }

    @AsyncTest(threads = 6, invocations = 200, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try (Connection c = ds.getConnection()) {
            Object phys = c.unwrap(Connection.class); // proxy; identity of the underlying is read below
            Object key = c.isWrapperFor(org.h2.jdbc.JdbcConnection.class) ? c.unwrap(org.h2.jdbc.JdbcConnection.class) : phys;
            if (!leased.add(key)) doubleLease.incrementAndGet();
            int now = nowLeased.incrementAndGet();
            maxLeased.accumulateAndGet(now, Math::max);
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT " + n + " + 1")) {
                r.next();
                if (r.getInt(1) != n + 1) wrongAnswer.incrementAndGet();
            } finally {
                nowLeased.decrementAndGet();
                leased.remove(key);
            }
            if (n % 25 == 0) ds.getHikariPoolMXBean().softEvictConnections();
        } catch (Exception e) {
            errors.incrementAndGet();
            System.out.println("PROBE error " + e);
        }
    }
}
