package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;
import org.apache.tomcat.jdbc.pool.PoolProperties;

/**
 * Invariants for a pool of 4 over H2 in-memory: a physical connection (H2 SESSION_ID) is never held by two
 * borrowers at once; at most 4 are leased at once; at most 4 physical sessions exist at the end.
 */
class TomcatJdbcPoolProbeTest {
    private Object pool;
    private DataSource ds;
    private String url;
    private final Set<Integer> inUse = ConcurrentHashMap.newKeySet();
    private final AtomicInteger leased = new AtomicInteger();
    private final AtomicInteger maxLeased = new AtomicInteger();
    private final AtomicInteger doubleLeases = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();
    private final Map<String, StackTraceElement[]> firstByType = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        url = "jdbc:h2:mem:p" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        PoolProperties p = new PoolProperties();
        p.setUrl(url);
        p.setDriverClassName("org.h2.Driver");
        p.setMaxActive(4);
        p.setMaxIdle(4);
        p.setMinIdle(0);
        p.setInitialSize(0);
        p.setMaxWait(30_000);
        org.apache.tomcat.jdbc.pool.DataSource b = new org.apache.tomcat.jdbc.pool.DataSource(p);
        pool = b;
        ds = b;
    }

    @AfterEach
    void tearDown() throws Exception {
        int sessions;
        try (Connection c = java.sql.DriverManager.getConnection(url); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS")) {
            r.next();
            sessions = r.getInt(1) - 1; // minus this check's own session
        }
        ((org.apache.tomcat.jdbc.pool.DataSource) pool).close(true);
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(8).map(String::valueOf).toList())));
        assertEquals(0, errors.get(), "borrows that threw");
        assertEquals(0, doubleLeases.get(), "a physical connection leased to two borrowers at once");
        assertTrue(maxLeased.get() <= 4, "leased at once: " + maxLeased.get());
        assertTrue(sessions <= 4, "physical H2 sessions open at the end: " + sessions);
    }

    @AsyncTest(threads = 6, invocations = 200, detectAll = true, timeoutMs = 300_000)
    void borrowUseReturn() {
        try (Connection c = ds.getConnection()) {
            maxLeased.accumulateAndGet(leased.incrementAndGet(), Math::max);
            int sid;
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT SESSION_ID()")) {
                r.next();
                sid = r.getInt(1);
            }
            if (!inUse.add(sid)) {
                doubleLeases.incrementAndGet();
            }
            Thread.onSpinWait();
            inUse.remove(sid);
            leased.decrementAndGet();
        } catch (Throwable e) {
            errors.incrementAndGet();
            firstByType.putIfAbsent(String.valueOf(e), e.getStackTrace());
        }
    }
}
